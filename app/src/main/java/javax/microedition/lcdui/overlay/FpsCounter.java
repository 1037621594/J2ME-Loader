/*
 * Copyright 2019 Yury Kharchenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package javax.microedition.lcdui.overlay;

import android.view.View;

import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;

import javax.microedition.lcdui.graphics.CanvasWrapper;
import javax.microedition.lcdui.graphics.FrameInterpolator;

public class FpsCounter extends TimerTask implements Layer {

	private final View view;
	private String prevFrameCount = "0";
	private String prevGameFrameCount = "0";
	private int totalFrameCount;
	private int totalGameFrameCount;
	private volatile boolean showGameFps;
	private volatile boolean showFps = true;
	private volatile boolean showTiming;
	private volatile FrameInterpolator frameInterpolator;
	private volatile String timingText;
	private final Timer timer;

	public FpsCounter(View view) {
		this.view = view;
		timer = new Timer("FpsCounter", true);
		timer.scheduleAtFixedRate(this, 0, 1000);
	}

	public void run() {
		prevFrameCount = String.valueOf(totalFrameCount);
		prevGameFrameCount = String.valueOf(totalGameFrameCount);
		totalFrameCount = 0;
		totalGameFrameCount = 0;
		FrameInterpolator interpolator = frameInterpolator;
		if (showTiming && interpolator != null) {
			FrameInterpolator.Timing timing = interpolator.consumeTiming();
			timingText = String.format(Locale.ROOT, "S %.2f  M %.2f  G %.2f ms  %dx",
					timing.snapshotMs, timing.motionMs, timing.drawMs, timing.outputScale);
		} else {
			timingText = null;
		}
		view.postInvalidate();
	}

	/**
	 * Counts a frame presented on screen.
	 */
	public void increment() {
		totalFrameCount++;
	}

	/**
	 * Counts a frame produced by the game.
	 */
	public void incrementGame() {
		totalGameFrameCount++;
	}

	/**
	 * When enabled, both the game frame rate and the presented frame rate are
	 * shown (they differ while frame generation is active).
	 */
	public void setShowGameFps(boolean showGameFps) {
		this.showGameFps = showGameFps;
	}

	public void setShowFps(boolean showFps) {
		this.showFps = showFps;
	}

	public void setShowTiming(boolean showTiming) {
		this.showTiming = showTiming;
		if (!showTiming) timingText = null;
	}

	public void setFrameInterpolator(FrameInterpolator frameInterpolator) {
		this.frameInterpolator = frameInterpolator;
	}

	public void paint(CanvasWrapper g) {
		g.setFillColor(0x90000000);
		g.setTextColor(0xFF00FF00);
		float top = 0;
		if (showFps) {
			g.drawBackgroundedText(showGameFps
					? prevGameFrameCount + " / " + prevFrameCount
					: prevFrameCount);
			top += g.getTextHeight();
		}
		if (showTiming && timingText != null) {
			g.drawBackgroundedText(timingText, top);
		}
	}

	public void stop() {
		timer.cancel();
	}
}
