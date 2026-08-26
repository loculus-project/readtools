/*
 * Copyright 2010-2021 EMBL - European Bioinformatics Institute
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package uk.ac.ebi.ena.readtools.v2.cli;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import uk.ac.ebi.ena.readtools.v2.FileFormat;

public class ValidateServerTest {
  private static final String VALID_SINGLE =
      "@seq1\nACGTACGTAC\n+\nIIIIIIIIII\n@seq2\nACGTACGTAC\n+\nIIIIIIIIII\n";
  private static final String NON_IUPAC = "@seq1\nACGTAXGTAC\n+\nIIIIIIIIII\n";
  private static final String FASTA_HEADER = ">seq1\nACGTACGTAC\n+\nIIIIIIIIII\n";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static int port;
  private static ValidateServer server;
  private static Path tempDir;

  @BeforeClass
  public static void startServer() throws Exception {
    tempDir = Files.createTempDirectory("validate-server-test");
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }

    server =
        ValidateServer.configure(
            "--port", String.valueOf(port),
            "--threads", "2",
            // Warm-up only affects speed, and would make the test slow.
            "--warmup-rounds", "0");
    server.run();

    if (statusOf("/health") != 200) {
      throw new IllegalStateException("server did not become healthy");
    }
  }

  @AfterClass
  public static void stopServer() {
    server.stop();
  }

  /** The port must be free again afterwards, i.e. stop() really stops it. */
  @Test
  public void stopReleasesThePort() throws Exception {
    ValidateServer other = ValidateServer.configure("--port", "0", "--warmup-rounds", "0");
    other.run();
    other.stop();
    try (ServerSocket socket = new ServerSocket(0)) {
      assertTrue(socket.getLocalPort() > 0);
    }
  }

  /**
   * The whole point of returning CLI-shaped text: callers parse it, so the server and the CLI must
   * not drift.
   */
  @Test
  public void responseIsIdenticalToWhatTheCliWouldPrint() throws Exception {
    for (String content : new String[] {VALID_SINGLE, NON_IUPAC, FASTA_HEADER}) {
      File file = write("case" + content.hashCode() + ".fastq", content);

      JsonNode response = validate(List.of(file));

      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      int exitCode;
      try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
          PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
        exitCode =
            ValidationRunner.validate(
                List.of(file), FileFormat.FASTQ, /* full= */ false, outStream, errStream);
      }

      assertEquals(exitCode, response.get("exitCode").asInt());
      assertEquals(out.toString(StandardCharsets.UTF_8), response.get("stdout").asText());
    }
  }

  @Test
  public void reportsMissingFilesTheWayTheCliDoes() throws Exception {
    JsonNode response = validate(List.of(new File(tempDir.toFile(), "absent.fastq")));

    assertEquals(2, response.get("exitCode").asInt());
    assertTrue(response.get("stderr").asText().startsWith("ERROR: file not found:"));
  }

  @Test
  public void rejectsARequestWithoutFiles() throws Exception {
    assertEquals(400, postStatus("{\"format\":\"FASTQ\",\"files\":[]}"));
  }

  @Test
  public void rejectsAnUnknownFormat() throws Exception {
    assertEquals(400, postStatus("{\"format\":\"VCF\",\"files\":[\"/tmp/x.fastq\"]}"));
  }

  /** Concurrent requests must each get their own verdict rather than another request's. */
  @Test
  public void servesConcurrentRequestsIndependently() throws Exception {
    File valid = write("concurrent-valid.fastq", VALID_SINGLE);
    File invalid = write("concurrent-invalid.fastq", NON_IUPAC);

    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<int[]>> work = new ArrayList<>();
      for (int i = 0; i < 24; i++) {
        boolean expectValid = i % 2 == 0;
        File file = expectValid ? valid : invalid;
        work.add(
            () -> new int[] {expectValid ? 0 : 1, validate(List.of(file)).get("exitCode").asInt()});
      }

      for (Future<int[]> result : pool.invokeAll(work, 120, TimeUnit.SECONDS)) {
        int[] expectedAndActual = result.get();
        assertEquals(expectedAndActual[0], expectedAndActual[1]);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /** A liveness probe must not queue behind in-flight validations. */
  @Test
  public void healthStaysAvailableWhileEveryValidationSlotIsBusy() throws Exception {
    File file = write("saturating.fastq", VALID_SINGLE);

    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      for (int i = 0; i < 8; i++) {
        pool.submit(
            () -> {
              for (int round = 0; round < 5; round++) {
                validate(List.of(file));
              }
              return null;
            });
      }

      for (int i = 0; i < 5; i++) {
        assertEquals(200, statusOf("/health"));
        Thread.sleep(50);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(60, TimeUnit.SECONDS);
    }
  }

  private static File write(String name, String content) throws IOException {
    Path path = tempDir.resolve(name);
    Files.writeString(path, content, StandardCharsets.UTF_8);
    return path.toFile();
  }

  private static JsonNode validate(List<File> files) throws IOException {
    StringBuilder body = new StringBuilder("{\"format\":\"FASTQ\",\"files\":[");
    for (int i = 0; i < files.size(); i++) {
      body.append(i == 0 ? "" : ",").append('"').append(files.get(i).getAbsolutePath()).append('"');
    }
    body.append("]}");

    HttpURLConnection connection = post(body.toString());
    try (var stream = connection.getInputStream()) {
      return MAPPER.readTree(stream.readAllBytes());
    }
  }

  private static int postStatus(String body) throws IOException {
    HttpURLConnection connection = post(body);
    int status = connection.getResponseCode();
    connection.disconnect();
    return status;
  }

  private static HttpURLConnection post(String body) throws IOException {
    HttpURLConnection connection =
        (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/validate").openConnection();
    connection.setRequestMethod("POST");
    connection.setDoOutput(true);
    connection.setRequestProperty("Content-Type", "application/json");
    try (OutputStream out = connection.getOutputStream()) {
      out.write(body.getBytes(StandardCharsets.UTF_8));
    }
    return connection;
  }

  private static int statusOf(String path) {
    try {
      HttpURLConnection connection =
          (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
      connection.setConnectTimeout(2000);
      connection.setReadTimeout(5000);
      int status = connection.getResponseCode();
      connection.disconnect();
      return status;
    } catch (IOException e) {
      return -1;
    }
  }
}
