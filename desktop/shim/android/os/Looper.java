package android.os;

import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * The main thread of the desktop app is the window's thread (JavaFX). The host tells Looper how to run something
 * there and how to recognise it; Handler posts through it.
 */
public final class Looper {
  private static final Looper MAIN = new Looper();
  static volatile Executor mainExecutor = Runnable::run;
  static volatile BooleanSupplier isMain = () -> false;

  public static void setMain(Executor runOnMain, BooleanSupplier onMainThread) {
    mainExecutor = runOnMain;
    isMain = onMainThread;
  }

  public static Looper getMainLooper() { return MAIN; }
  public static Looper myLooper() { return isMain.getAsBoolean() ? MAIN : null; }
}
