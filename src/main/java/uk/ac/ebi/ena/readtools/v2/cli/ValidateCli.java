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
import java.io.File;
import java.util.List;
import java.util.stream.Collectors;
import uk.ac.ebi.ena.readtools.v2.FileFormat;

/**
 * Standalone CLI wrapper around the v2 validator, running the same client-side read validation that
 * webin-cli performs, without the manifest / upload machinery.
 *
 * <p>Usage: java -cp readtools-all.jar uk.ac.ebi.ena.readtools.v2.cli.ValidateCli \ --format FASTQ
 * [--full] file1 [file2]
 */
public class ValidateCli {

  @Parameter(
      names = {"--format", "-f"},
      description = "File format: FASTQ, BAM or CRAM",
      required = true)
  private FileFormat format;

  @Parameter(
      names = {"--full"},
      description =
          "Validate up to 100M reads (webin-cli 'extended' mode). Default is quick: first 100k.")
  private boolean full = false;

  @Parameter(description = "<file> [file2]  (two files = paired FASTQ)", required = true)
  private List<String> files = new java.util.ArrayList<>();

  @Parameter(
      names = {"--help", "-h"},
      help = true)
  private boolean help = false;

  public static void main(String[] args) {
    // `java -jar readtools.jar server ...` starts the warm validation server instead.
    if (args.length > 0 && "server".equals(args[0])) {
      ValidateServer.main(java.util.Arrays.copyOfRange(args, 1, args.length));
      return;
    }

    ValidateCli cli = new ValidateCli();
    JCommander jc =
        JCommander.newBuilder().addObject(cli).programName("readtools-validate").build();

    try {
      jc.parse(args);
    } catch (Exception e) {
      System.err.println("ERROR: " + e.getMessage());
      jc.usage();
      System.exit(2);
    }

    if (cli.help) {
      jc.usage();
      return;
    }

    System.exit(cli.run());
  }

  private int run() {
    List<File> fileList = files.stream().map(File::new).collect(Collectors.toList());
    return ValidationRunner.validate(fileList, format, full, System.out, System.err);
  }
}
