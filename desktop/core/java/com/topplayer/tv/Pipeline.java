package com.topplayer.tv;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One helper thread produces items while the calling thread consumes them, in the same order. Items travel in
 * batches through a bounded queue, so memory stays small and the producer waits when the consumer is slower.
 *
 * Used by the playlist import: one thread reads and classifies the playlist while the importer thread (which owns the
 * database transaction) stores the rows. Pure Java so it can be tested on a computer.
 */
final class Pipeline {
  interface Producer<T> {
    void produce(Sink<T> sink) throws Exception;
  }

  interface Sink<T> {
    /** @return false when the consumer failed: the producer should stop as soon as possible. */
    boolean put(T item);
  }

  interface Consumer<T> {
    void accept(T item) throws Exception;
  }

  private static final Object END = new Object();

  private Pipeline() {}

  static <T> void run(Producer<T> producer, Consumer<T> consumer, int batchSize, int queueBatches) throws Exception {
    final ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(queueBatches);
    final AtomicBoolean abort = new AtomicBoolean();
    final AtomicReference<Throwable> producerError = new AtomicReference<>();

    Thread thread = new Thread(() -> {
      final BatchSink<T> sink = new BatchSink<>(queue, abort, batchSize);
      try {
        producer.produce(sink);
        sink.flush();
      } catch (Throwable t) {
        producerError.set(t);
      } finally {
        offer(queue, END, abort);
      }
    }, "import-parse");
    thread.setDaemon(true);
    thread.start();

    Throwable failure = null;
    try {
      while (true) {
        Object o = queue.take();
        if (o == END) break;
        @SuppressWarnings("unchecked")
        List<T> batch = (List<T>) o;
        for (int i = 0; i < batch.size(); i++) consumer.accept(batch.get(i));
      }
    } catch (Throwable t) {
      failure = t;
      abort.set(true);
      thread.interrupt();
    }
    thread.join();
    if (failure != null) {
      if (failure instanceof Exception) throw (Exception) failure;
      if (failure instanceof Error) throw (Error) failure;
      throw new IllegalStateException(failure);
    }
    Throwable pe = producerError.get();
    if (pe != null) {
      if (pe instanceof Exception) throw (Exception) pe;
      if (pe instanceof Error) throw (Error) pe;
      throw new IllegalStateException(pe);
    }
  }

  /** Puts an object on the queue, waiting while it is full. False when the run was aborted. */
  private static boolean offer(ArrayBlockingQueue<Object> queue, Object o, AtomicBoolean abort) {
    try {
      while (!abort.get()) {
        if (queue.offer(o, 100, TimeUnit.MILLISECONDS)) return true;
      }
    } catch (InterruptedException ignored) {
      // the consumer failed and interrupted us
    }
    return false;
  }

  private static final class BatchSink<T> implements Sink<T> {
    private final ArrayBlockingQueue<Object> queue;
    private final AtomicBoolean abort;
    private final int size;
    private List<T> batch;

    BatchSink(ArrayBlockingQueue<Object> queue, AtomicBoolean abort, int size) {
      this.queue = queue;
      this.abort = abort;
      this.size = size;
      this.batch = new ArrayList<>(size);
    }

    @Override
    public boolean put(T item) {
      if (abort.get()) return false;
      batch.add(item);
      if (batch.size() >= size) return flush();
      return true;
    }

    boolean flush() {
      if (batch.isEmpty()) return !abort.get();
      List<T> full = batch;
      batch = new ArrayList<>(size);
      return offer(queue, full, abort);
    }
  }
}
