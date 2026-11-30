package android.os;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Runs work on the main (window) thread, now or after a delay; delayed work can be taken back. */
public class Handler {
  private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "tp-handler-timer");
    t.setDaemon(true);
    return t;
  });
  private final Map<Runnable, List<ScheduledFuture<?>>> pending = new IdentityHashMap<>();

  public Handler() {}
  public Handler(Looper l) {}

  public boolean post(Runnable r) {
    Looper.mainExecutor.execute(r);
    return true;
  }

  public boolean postDelayed(Runnable r, long ms) {
    final ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
    synchronized (pending) {
      holder[0] = timer.schedule(() -> {
        synchronized (pending) {
          List<ScheduledFuture<?>> l = pending.get(r);
          if (l != null) {
            l.remove(holder[0]);
            if (l.isEmpty()) pending.remove(r);
          }
        }
        Looper.mainExecutor.execute(r);
      }, Math.max(0, ms), TimeUnit.MILLISECONDS);
      pending.computeIfAbsent(r, k -> new ArrayList<>()).add(holder[0]);
    }
    return true;
  }

  public void removeCallbacks(Runnable r) {
    synchronized (pending) {
      List<ScheduledFuture<?>> l = pending.remove(r);
      if (l != null) for (ScheduledFuture<?> f : l) f.cancel(false);
    }
  }

  public void removeCallbacksAndMessages(Object token) {
    synchronized (pending) {
      for (List<ScheduledFuture<?>> l : pending.values()) for (ScheduledFuture<?> f : l) f.cancel(false);
      pending.clear();
    }
  }
}
