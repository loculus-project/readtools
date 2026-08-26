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

import java.io.File;
import java.io.PrintStream;
import java.util.List;
import uk.ac.ebi.ena.readtools.v2.FileFormat;
import uk.ac.ebi.ena.readtools.v2.validator.ReadsValidationException;
import uk.ac.ebi.ena.readtools.v2.validator.ValidatorWrapper;

/**
 * The validation run itself, factored out of {@link ValidateCli} so that {@link ValidateServer} can
 * execute exactly the same code and produce byte-identical output.
 *
 * <p>Callers parse the report text, so it is a compatibility surface: {@link ValidateServer}
 * returns it verbatim over HTTP and the CLI prints it to stdout. Both must stay identical.
 *
 * <p>Stateless and safe to call concurrently: a fresh {@link ValidatorWrapper} is built per call
 * and nothing is shared between calls.
 */
public final class ValidationRunner {
  // webin-cli's own limits: quick = first 100k reads, extended = first 100M reads.
  public static final long QUICK_READ_LIMIT = 100_000L;
  public static final long EXTENDED_READ_LIMIT = 100_000_000L;

  private ValidationRunner() {}

  /**
   * Validates the given files and writes the report to {@code out}.
   *
   * @return the exit code {@link ValidateCli} would return: 0 valid, 1 invalid, 2 bad input.
   */
  public static int validate(
      List<File> files, FileFormat format, boolean full, PrintStream out, PrintStream err) {
    for (File f : files) {
      if (!f.isFile()) {
        err.println("ERROR: file not found: " + f.getPath());
        return 2;
      }
    }

    long limit = full ? EXTENDED_READ_LIMIT : QUICK_READ_LIMIT;
    ValidatorWrapper wrapper = new ValidatorWrapper(files, format, limit);

    try {
      wrapper.run();
    } catch (ReadsValidationException e) {
      out.println("RESULT: INVALID");
      out.println("  " + e.getMessage());
      return 1;
    } catch (RuntimeException e) {
      out.println("RESULT: INVALID (file structure / parse error)");
      out.println("  " + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage()));
      return 1;
    }

    out.println("RESULT: VALID");
    out.println("  format:       " + format);
    out.println("  mode:         " + (full ? "full (<=100M reads)" : "quick (<=100k reads)"));
    if (format == FileFormat.FASTQ && files.size() > 1) {
      out.println("  paired:       " + wrapper.isPaired());
    }
    wrapper
        .getFileQualityStats()
        .forEach(
            s ->
                out.printf(
                    "  %s: reads=%d, highQuality(avg>=30)=%d%n",
                    s.getFile().getName(), s.getReadCount(), s.getHighQualityReadCount()));
    return 0;
  }
}
