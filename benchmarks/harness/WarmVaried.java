import java.io.File;
import java.util.*;
import java.lang.management.ManagementFactory;
import uk.ac.ebi.ena.readtools.v2.FileFormat;
import uk.ac.ebi.ena.readtools.v2.validator.ValidatorWrapper;

/** Cycles through DISTINCT file pairs so warm-up isn't flattered by re-reading one file. */
public class WarmVaried {
  public static void main(String[] a) throws Exception {
    System.err.printf("jvm-boot-to-main: %.3f s%n",
        ManagementFactory.getRuntimeMXBean().getUptime()/1000.0);
    int n = Integer.parseInt(a[0]);
    List<List<File>> pairs = new ArrayList<>();
    for (int i = 1; i + 1 < a.length; i += 2)
      pairs.add(List.of(new File(a[i]), new File(a[i+1])));
    for (int i = 0; i < n; i++) {
      List<File> p = pairs.get(i % pairs.size());
      long t0 = System.nanoTime();
      new ValidatorWrapper(p, FileFormat.FASTQ, 100_000L).run();
      System.err.printf("iter %2d [%s]: %.3f s%n", i, p.get(0).getName(),
          (System.nanoTime()-t0)/1e9);
    }
  }
}
