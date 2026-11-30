package com.topplayer.tv;

import javafx.application.Application;
import javafx.stage.Stage;

/** The JavaFX side of the start: one window, built by MainActivity (the same role as the TV's activity). */
public final class DesktopApp extends Application {
  private MainActivity act;

  @Override
  public void start(Stage stage) {
    act = new MainActivity(stage);
    act.start();
  }

  @Override
  public void stop() {
    if (act != null) act.onStop();
  }
}
