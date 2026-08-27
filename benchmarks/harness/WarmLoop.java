import java.io.File;
import java.util.List;
import java.util.ArrayList;
import java.lang.management.ManagementFactory;
import uk.ac.ebi.ena.readtools.v2.FileFormat;
import uk.ac.ebi.ena.readtools.v2.validator.ValidatorWrapper;

public class WarmLoop {
  public static void main(String[] args) throws Exception {
    // JVM uptime at entry to main = boot cost (VM init + classload of main)
    double bootMs = ManagementFactory.getRuntimeMXBean().getUptime();
    System.err.printf("jvm-boot-to-main: %.3f s%n", bootMs / 1000.0);
    int n = Integer.parseInt(args[0]);
    List<File> files = new ArrayList<>();
    for (int i = 1; i < args.length; i++) files.add(new File(args[i]));
    for (int i = 0; i < n; i++) {
      long t0 = System.nanoTime();
      new ValidatorWrapper(files, FileFormat.FASTQ, 100_000L).run();
      long t1 = System.nanoTime();
      System.err.printf("iter %2d: %.3f s  (jvm uptime at end %.3f s)%n",
          i, (t1 - t0) / 1e9, ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0);
    }
  }
}
