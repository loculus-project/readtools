import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import uk.ac.ebi.ena.readtools.v2.FileFormat;
import uk.ac.ebi.ena.readtools.v2.validator.ValidatorWrapper;

/** Warm JVM + N concurrent validations: tests thread-safety and throughput. */
public class WarmConcurrent {
  public static void main(String[] a) throws Exception {
    int threads = Integer.parseInt(a[0]), rounds = Integer.parseInt(a[1]);
    List<List<File>> pairs = new ArrayList<>();
    for (int i = 2; i + 1 < a.length; i += 2)
      pairs.add(List.of(new File(a[i]), new File(a[i+1])));
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    for (int r = 0; r < rounds; r++) {
      long t0 = System.nanoTime();
      List<Future<String>> fs = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        List<File> p = pairs.get(t % pairs.size());
        fs.add(ex.submit(() -> {
          ValidatorWrapper w = new ValidatorWrapper(p, FileFormat.FASTQ, 100_000L);
          w.run();
          return p.get(0).getName()+":paired="+w.isPaired();
        }));
      }
      Set<String> res = new TreeSet<>();
      for (Future<String> f : fs) res.add(f.get());
      double s = (System.nanoTime()-t0)/1e9;
      System.err.printf("round %d: %d concurrent in %.3f s -> %.3f s/validation  %s%n",
          r, threads, s, s/threads, res);
    }
    ex.shutdown();
  }
}
