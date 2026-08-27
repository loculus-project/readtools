import java.io.File;
import java.util.*;
import java.lang.management.*;
import uk.ac.ebi.ena.readtools.v2.FileFormat;
import uk.ac.ebi.ena.readtools.v2.validator.ValidatorWrapper;

/** Reports per-iteration CPU time (immune to other processes stealing wall-clock). */
public class WarmCpu {
  public static void main(String[] a) throws Exception {
    ThreadMXBean tm = ManagementFactory.getThreadMXBean();
    int n = Integer.parseInt(a[0]);
    List<List<File>> pairs = new ArrayList<>();
    for (int i = 1; i + 1 < a.length; i += 2)
      pairs.add(List.of(new File(a[i]), new File(a[i+1])));
    double[] cpu = new double[n], wall = new double[n];
    for (int i = 0; i < n; i++) {
      List<File> p = pairs.get(i % pairs.size());
      long c0 = tm.getCurrentThreadCpuTime(), w0 = System.nanoTime();
      new ValidatorWrapper(p, FileFormat.FASTQ, 100_000L).run();
      cpu[i] = (tm.getCurrentThreadCpuTime()-c0)/1e9; wall[i] = (System.nanoTime()-w0)/1e9;
    }
    // discard first 6 (cold + JIT warmup), report min and median of the rest
    double[] s = Arrays.copyOfRange(cpu, 6, n); Arrays.sort(s);
    double[] sw = Arrays.copyOfRange(wall, 6, n); Arrays.sort(sw);
    System.err.printf("cold-cpu %.3f | steady CPU min %.3f med %.3f | steady WALL min %.3f med %.3f%n",
        cpu[0], s[0], s[s.length/2], sw[0], sw[sw.length/2]);
  }
}
