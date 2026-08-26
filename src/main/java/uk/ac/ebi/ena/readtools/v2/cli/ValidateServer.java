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

import com.beust.jcommander.JCommander;
import com.beust.jcommander.Parameter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import uk.ac.ebi.ena.readtools.v2.FileFormat;

/**
 * A long-lived HTTP server that runs the same validation as {@link ValidateCli}, but in a JVM that
 * stays warm between requests.
 *
 * <p>Why: a cold {@code java -jar readtools.jar} spends roughly half its wall time on classloading
 * and JIT warm-up that a fresh process throws away every call. Keeping one JVM warm removes that,
 * and — because the validation path holds no shared mutable state — lets several validations run
 * concurrently in it rather than forking one JVM per file pair.
 *
 * <p>Protocol (JSON over HTTP, bound to loopback by default):
 *
 * <pre>
 *   POST /validate  {"files": ["/path/R1.fastq", "/path/R2.fastq"],
 *                    "format": "FASTQ", "full": false}
 *              ->   {"exitCode": 0, "stdout": "RESULT: VALID\n...", "stderr": ""}
 *   GET  /health    -> 200 {"status":"ok"} once warm, 503 while still warming up
 * </pre>
 *
 * <p>{@code stdout}/{@code stderr} are what the CLI would have printed for the same arguments, so
 * callers that already parse the CLI's output keep working unchanged.
 */
public class ValidateServer {
  private static final int MAX_REQUEST_BYTES = 1 << 20;

  @Parameter(
      names = {"--host"},
      description = "Address to bind to. Loopback by default: this server does no authentication.")
  private String host = "127.0.0.1";

  @Parameter(
      names = {"--port", "-p"},
      description = "Port to listen on")
  private int port = 5001;

  @Parameter(
      names = {"--threads", "-t"},
      description =
          "Maximum validations to run concurrently. Further requests queue. Each one holds a"
              + " read buffer and a pairing Bloom filter, so this also bounds heap use.")
  private int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);

  @Parameter(
      names = {"--warmup-rounds"},
      description =
          "Validations of synthetic reads to run before reporting healthy, so the first real"
              + " request does not pay JIT warm-up. 0 disables warm-up.")
  private int warmupRounds = 3;

  @Parameter(
      names = {"--warmup-reads"},
      description = "Reads per synthetic warm-up file")
  private int warmupReads = 100_000;

  @Parameter(
      names = {"--help", "-h"},
      help = true)
  private boolean help = false;

  private final ObjectMapper mapper = new ObjectMapper();
  private Semaphore validationSlots;
  private HttpServer httpServer;
  private ExecutorService executor;
  private final AtomicBoolean ready = new AtomicBoolean(false);
  private Path healthProbeFile;

  public static void main(String[] args) {
    ValidateServer server = configure(args);
    if (server == null) {
      return;
    }

    try {
      server.run();
    } catch (IOException e) {
      System.err.println("ERROR: could not start server: " + e.getMessage());
      System.exit(2);
    }
  }

  /** Parses arguments into a configured server, or null if usage was all that was asked for. */
  static ValidateServer configure(String... args) {
    ValidateServer server = new ValidateServer();
    JCommander jc =
        JCommander.newBuilder().addObject(server).programName("readtools-validate server").build();

    try {
      jc.parse(args);
    } catch (Exception e) {
      System.err.println("ERROR: " + e.getMessage());
      jc.usage();
      System.exit(2);
    }

    if (server.help) {
      jc.usage();
      return null;
    }
    return server;
  }

  /** Starts listening and returns once the server is warmed up and serving. */
  void run() throws IOException {
    validationSlots = new Semaphore(threads);

    httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
    // Without an explicit executor HttpServer runs every handler on the dispatch thread, i.e.
    // serially, which would give up the concurrency this server exists to provide.
    //
    // The pool is deliberately unbounded and the concurrency limit lives in a semaphore instead.
    // A fixed pool of --threads would make /health queue behind in-flight validations, so a
    // merely busy server would fail its liveness probe and get restarted -- which in the Loculus
    // pod also evicts deacon's multi-gigabyte in-memory index. Threads are cheap; what needs
    // bounding is the number of validations allocating read buffers at once, and that is exactly
    // what the semaphore bounds.
    executor = Executors.newCachedThreadPool();
    httpServer.setExecutor(executor);

    httpServer.createContext("/validate", this::handleValidate);
    httpServer.createContext("/health", this::handleHealth);

    Runtime.getRuntime().addShutdownHook(new Thread(this::stop));

    httpServer.start();
    System.err.printf(
        "readtools validation server listening on %s:%d (%d threads)%n", host, port, threads);

    healthProbeFile = writeHealthProbeFile();
    warmUp();
    ready.set(true);
    System.err.println("readtools validation server ready");
  }

  /** Stops listening and releases the handler threads. */
  void stop() {
    if (httpServer != null) {
      httpServer.stop(0);
    }
    if (executor != null) {
      executor.shutdownNow();
    }
  }

  private void handleValidate(HttpExchange exchange) throws IOException {
    try {
      if (!"POST".equals(exchange.getRequestMethod())) {
        respondError(exchange, 405, "only POST is supported");
        return;
      }

      JsonNode request;
      try (InputStream body = exchange.getRequestBody()) {
        byte[] raw = body.readNBytes(MAX_REQUEST_BYTES);
        // Otherwise an oversized body arrives as truncated JSON and is reported as malformed.
        if (body.read() != -1) {
          respondError(exchange, 413, "request body larger than " + MAX_REQUEST_BYTES + " bytes");
          return;
        }
        request = mapper.readTree(raw);
      } catch (IOException | RuntimeException e) {
        respondError(exchange, 400, "could not parse request body: " + e.getMessage());
        return;
      }

      List<File> files = new ArrayList<>();
      JsonNode filesNode = request == null ? null : request.get("files");
      if (filesNode == null || !filesNode.isArray() || filesNode.isEmpty()) {
        respondError(exchange, 400, "'files' must be a non-empty array of paths");
        return;
      }
      filesNode.forEach(node -> files.add(new File(node.asText())));

      FileFormat format;
      try {
        format = FileFormat.valueOf(request.path("format").asText("FASTQ"));
      } catch (IllegalArgumentException e) {
        respondError(exchange, 400, "unknown format: " + request.path("format").asText());
        return;
      }
      boolean full = request.path("full").asBoolean(false);

      try {
        validationSlots.acquire();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        respondError(exchange, 503, "server is shutting down");
        return;
      }
      try {
        respondJson(exchange, 200, validateToJson(files, format, full));
      } finally {
        validationSlots.release();
      }
    } catch (Throwable e) {
      // Throwable, not RuntimeException: a validation large enough to exhaust the heap throws
      // OutOfMemoryError, which is an Error. Letting it escape leaves the exchange unanswered, so
      // the caller waits out its whole timeout instead of being told the request failed.
      ObjectNode response = mapper.createObjectNode();
      response.put("exitCode", 2);
      response.put("stdout", "");
      response.put("stderr", "ERROR: " + describe(e));
      respondJson(exchange, 500, response);
    }
  }

  /** Runs one validation, capturing what the CLI would have printed. */
  private ObjectNode validateToJson(List<File> files, FileFormat format, boolean full) {
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    int exitCode;
    try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
      try {
        exitCode = ValidationRunner.validate(files, format, full, out, err);
      } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
        // ValidateCli would have died here and the caller would have seen a stack trace on
        // stderr with no RESULT line; reproduce that shape rather than inventing a verdict.
        exitCode = 2;
        e.printStackTrace(new PrintWriter(err, true));
      }
    }

    ObjectNode response = mapper.createObjectNode();
    response.put("exitCode", exitCode);
    response.put("stdout", outBytes.toString(StandardCharsets.UTF_8));
    response.put("stderr", errBytes.toString(StandardCharsets.UTF_8));
    return response;
  }

  /**
   * Liveness plus a real validation of a one-read file, so a JVM that is up but whose validation
   * path is broken (or wedged with every thread busy) does not report healthy.
   */
  private void handleHealth(HttpExchange exchange) throws IOException {
    ObjectNode response = mapper.createObjectNode();

    if (!ready.get()) {
      response.put("status", "warming-up");
      respondJson(exchange, 503, response);
      return;
    }

    ObjectNode probe =
        validateToJson(List.of(healthProbeFile.toFile()), FileFormat.FASTQ, /* full= */ false);
    if (probe.get("exitCode").asInt() != 0) {
      response.put("status", "unhealthy");
      response.put("detail", probe.get("stdout").asText() + probe.get("stderr").asText());
      respondJson(exchange, 503, response);
      return;
    }

    response.put("status", "ok");
    response.put("threads", threads);
    response.put("availableSlots", validationSlots.availablePermits());
    respondJson(exchange, 200, response);
  }

  /**
   * Validates synthetic reads a few times so the hot parse/validate loop is JIT-compiled before the
   * first real request. One pass is not enough: the profiling this server is based on saw steady
   * state only after three or four.
   */
  private void warmUp() {
    if (warmupRounds <= 0) {
      return;
    }
    try {
      Path dir = Files.createTempDirectory("readtools-warmup");
      dir.toFile().deleteOnExit();
      List<File> pair =
          List.of(
              writeSyntheticFastq(dir.resolve("warmup_1.fastq"), 1).toFile(),
              writeSyntheticFastq(dir.resolve("warmup_2.fastq"), 2).toFile());

      for (int round = 0; round < warmupRounds; round++) {
        long start = System.nanoTime();
        ObjectNode result = validateToJson(pair, FileFormat.FASTQ, /* full= */ false);
        System.err.printf(
            "warm-up %d/%d: %.2fs (exit %d)%n",
            round + 1,
            warmupRounds,
            (System.nanoTime() - start) / 1e9,
            result.get("exitCode").asInt());
      }

      for (File file : pair) {
        Files.deleteIfExists(file.toPath());
      }
      Files.deleteIfExists(dir);
    } catch (IOException | UncheckedIOException e) {
      // Warm-up is an optimisation; a failure here must not stop the server serving.
      System.err.println("WARNING: warm-up skipped: " + describe(e));
    }
  }

  private Path writeSyntheticFastq(Path path, int mate) throws IOException {
    String bases = "ACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGTACGT";
    String quality = "I".repeat(bases.length());
    StringBuilder buffer = new StringBuilder(1 << 16);
    try (var writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
      for (int i = 0; i < warmupReads; i++) {
        buffer
            .append('@')
            .append("warmup")
            .append(i)
            .append('/')
            .append(mate)
            .append('\n')
            .append(bases)
            .append("\n+\n")
            .append(quality)
            .append('\n');
        if (buffer.length() > 1 << 16) {
          writer.write(buffer.toString());
          buffer.setLength(0);
        }
      }
      writer.write(buffer.toString());
    }
    path.toFile().deleteOnExit();
    return path;
  }

  private Path writeHealthProbeFile() throws IOException {
    Path path = Files.createTempFile("readtools-health", ".fastq");
    Files.writeString(path, "@probe\nACGTACGTAC\n+\nIIIIIIIIII\n", StandardCharsets.UTF_8);
    path.toFile().deleteOnExit();
    return path;
  }

  private static String describe(Throwable e) {
    return e.getMessage() == null ? e.getClass().getName() : e.getMessage();
  }

  private void respondError(HttpExchange exchange, int status, String message) throws IOException {
    ObjectNode response = mapper.createObjectNode();
    response.put("error", message);
    respondJson(exchange, status, response);
  }

  private void respondJson(HttpExchange exchange, int status, ObjectNode body) throws IOException {
    byte[] bytes = mapper.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }
}
