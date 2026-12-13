/*
 * Copyright 2026 J2ME-Loader contributors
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

package javax.microedition.lcdui.graphics;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.List;

import javax.microedition.util.ContextHolder;

/**
 * Generates intermediate frames between two consecutive game frames.
 * <p>
 * The game keeps producing frames at its own pace; this class keeps the last
 * two of them. When game frame N arrives, the pair (N-1, N) is played back
 * over the following game frame interval: every presented frame shows the
 * position {@code t = elapsed / interval} between the two, computed on the GPU
 * by {@link GpuFrameGen}. That costs one game frame of latency.
 * <p>
 * Threading: {@link #onNewFrame(Bitmap)} is called from the game thread,
 * {@link #render(long, boolean)} and the other GL methods from the GL thread.
 */
public class FrameInterpolator {
	private static final String TAG = FrameInterpolator.class.getName();

	public static final int MODE_OFF = 0;
	public static final int MODE_GPU = 1;

	/** Mean absolute pixel difference (0..255) above which a cut is assumed. */
	private static final float SCENE_CUT_THRESHOLD = 24f;
	/** Mean absolute pixel difference below which the picture is considered static. */
	private static final float STATIC_THRESHOLD = 0.35f;
	/** Positions closer than this to the current frame are served by the game frame itself. */
	private static final float EDGE_EPSILON = 0.02f;
	private static final long MIN_INTERVAL_NANOS = 8_000_000L;
	private static final long MAX_INTERVAL_NANOS = 200_000_000L;
	private static final long DEFAULT_DISPLAY_INTERVAL_NANOS = 16_666_667L;

	/** Called when frame generation turns itself off because the GPU path cannot run. */
	public interface UnavailableListener {
		void onUnavailable(String reason);
	}

	private final Object frameLock = new Object();
	private final Paint snapshotPaint = new Paint();

	private volatile int mode = MODE_OFF;
	private volatile boolean pixelSnap = true;
	private volatile int blockSize = 8;
	private volatile int scale;
	private volatile int maxFps;
	private volatile UnavailableListener unavailableListener;
	private final long displayIntervalNanos;

	// guarded by frameLock
	private final List<Bitmap> pool = new ArrayList<>(3);
	private Bitmap prevBitmap;
	private Bitmap currBitmap;
	private int width;
	private int height;
	private boolean hasPair;
	/** The newest pair is neither a scene cut nor a static picture. */
	private boolean eligible;
	private long currFrameNanos;
	private volatile long intervalNanos = 33_000_000L;
	private long pairId;
	/** Pixels of the previous (diffA) and the newest (diffB) game frame. */
	private int[] diffA;
	private int[] diffB;

	// GL thread only, guarded by frameLock
	private GpuFrameGen gpu;
	private long uploadedPairId = -1;

	// main thread only
	private long lastPresentNanos;

	public FrameInterpolator() {
		snapshotPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
		snapshotPaint.setFilterBitmap(false);
		displayIntervalNanos = readDisplayIntervalNanos();
	}

	public void setUnavailableListener(UnavailableListener listener) {
		this.unavailableListener = listener;
	}

	public void setMode(int mode) {
		this.mode = mode == MODE_GPU ? MODE_GPU : MODE_OFF;
	}

	public int getMode() {
		return mode;
	}

	/**
	 * Keeps the hard edges of pixel art: interpolated pixels are taken from one
	 * of the two game frames instead of being blended.
	 */
	public void setPixelSnap(boolean pixelSnap) {
		this.pixelSnap = pixelSnap;
	}

	public boolean isPixelSnap() {
		return pixelSnap;
	}

	/**
	 * Motion estimation block edge in pixels: 8 (standard) or 4 (fine, slower).
	 * Finer blocks track moving object edges more accurately, reducing ghosting.
	 */
	public void setBlockSize(int size) {
		this.blockSize = size == 4 ? 4 : 8;
	}

	public void setScale(int scale) {
		this.scale = scale == 1 || scale == 2 || scale == 4 ? scale : 0;
	}

	/**
	 * @param maxFps highest frame rate to present, 0 for the display refresh rate
	 */
	public void setMaxFps(int maxFps) {
		this.maxFps = Math.max(0, maxFps);
	}

	/**
	 * Reports a new game frame. Called from the game thread while the game
	 * buffer lock is held.
	 *
	 * @param source the frame that was just produced
	 */
	public void onNewFrame(Bitmap source) {
		if (mode == MODE_OFF || source == null) {
			return;
		}
		final int w = source.getWidth();
		final int h = source.getHeight();
		if (w <= 0 || h <= 0) {
			return;
		}
		synchronized (frameLock) {
			if (w != width || h != height) {
				reset(w, h);
			}

			final long now = System.nanoTime();
			Bitmap target = obtainBuffer(w, h);
			target.setDensity(source.getDensity());
			new android.graphics.Canvas(target).drawBitmap(source, 0, 0, snapshotPaint);

			// the previous newest frame becomes the previous one, its pixels are reused
			int[] swap = diffA;
			diffA = diffB;
			diffB = swap;
			target.getPixels(diffB, 0, w, 0, 0, w, h);

			prevBitmap = currBitmap;
			currBitmap = target;

			if (prevBitmap != null) {
				float diff = meanAbsDiff(diffA, diffB);
				hasPair = true;
				eligible = diff <= SCENE_CUT_THRESHOLD && diff >= STATIC_THRESHOLD;
			} else {
				hasPair = false;
				eligible = false;
			}

			if (currFrameNanos != 0) {
				long delta = now - currFrameNanos;
				if (delta > MIN_INTERVAL_NANOS && delta < MAX_INTERVAL_NANOS) {
					intervalNanos = (intervalNanos * 3 + delta) / 4;
				}
			}
			currFrameNanos = now;
			pairId++;
		}
	}

	/**
	 * Draws the frame for the given moment into the interpolation texture. GL thread.
	 *
	 * @param nowNanos   current time, {@link System#nanoTime()}
	 * @param filter use linear filtering when displaying the result
	 * @return false when the renderer should upload the untouched game frame
	 */
	public boolean render(long nowNanos, boolean filter) {
		if (mode == MODE_OFF) {
			return false;
		}
		final GpuFrameGen g;
		final long renderingPair;
		synchronized (frameLock) {
			if (!hasPair || !eligible || noBenefit() || prevBitmap == null || currBitmap == null) {
				return false;
			}
			long elapsed = nowNanos - currFrameNanos;
			if (elapsed >= intervalNanos * (1f - EDGE_EPSILON)) {
				return false;
			}

			if (gpu == null) {
				gpu = new GpuFrameGen();
			}
			if (!gpu.isReady() && !gpu.init(filter)) {
				return fail();
			}
			if (gpu.configure(blockSize, scale)) {
				uploadedPairId = -1;
			}
			if (uploadedPairId != pairId) {
				if (!gpu.setFrames(prevBitmap, currBitmap, diffA, diffB, uploadedPairId == pairId - 1)) {
					return fail();
				}
				uploadedPairId = pairId;
			}
			g = gpu;
			renderingPair = pairId;
		}
		boolean prepared = g.prepareMotion();
		final float position;
		synchronized (frameLock) {
			if (mode == MODE_OFF || renderingPair != pairId) return false;
			if (!prepared) {
				eligible = false;
				return false;
			}
			position = (float) (System.nanoTime() - currFrameNanos) / intervalNanos;
		}
		return position < 1f - EDGE_EPSILON && g.draw(position, pixelSnap);
	}

	public int getOutputTexture() {
		return gpu.outputTexture();
	}

	public int getOutputWidth() {
		return gpu.outputWidth();
	}

	public int getOutputHeight() {
		return gpu.outputHeight();
	}

	private boolean fail() {
		final String reason = gpu.getError();
		Log.w(TAG, "GPU frame generation is not available: " + reason);
		mode = MODE_OFF;
		UnavailableListener listener = unavailableListener;
		if (listener != null) {
			listener.onUnavailable(reason);
		}
		return false;
	}

	/**
	 * @return true while the current frame pair is still being played back, so
	 * the renderer should keep asking for frames on every vsync
	 */
	public boolean hasPendingInterpolation(long nowNanos) {
		if (mode == MODE_OFF) {
			return false;
		}
		synchronized (frameLock) {
			if (!hasPair || !eligible || noBenefit()) {
				return false;
			}
			return nowNanos - currFrameNanos < intervalNanos;
		}
	}

	/**
	 * Throttles the presented frame rate to the configured maximum. Called once
	 * per vsync from the main thread.
	 *
	 * @return true if a frame should be presented for this vsync
	 */
	public boolean shouldPresent(long nowNanos) {
		if (nowNanos - lastPresentNanos >= presentIntervalNanos() - displayIntervalNanos / 2) {
			lastPresentNanos = nowNanos;
			return true;
		}
		return false;
	}

	/** GL thread: the GL context was (re)created, all GL objects are gone. */
	public void onSurfaceCreated() {
		synchronized (frameLock) {
			if (gpu != null) {
				gpu.invalidate();
			}
			uploadedPairId = -1;
		}
	}

	/** GL thread: frees the GL objects. */
	public void releaseGl() {
		synchronized (frameLock) {
			if (gpu != null) {
				gpu.release();
				gpu = null;
			}
			uploadedPairId = -1;
		}
	}

	/** Drops the buffered frames, the GL objects are freed by {@link #releaseGl()}. */
	public void release() {
		mode = MODE_OFF;
		synchronized (frameLock) {
			pool.clear();
			prevBitmap = null;
			currBitmap = null;
			hasPair = false;
			width = 0;
			height = 0;
		}
	}

	private void reset(int w, int h) {
		pool.clear();
		prevBitmap = null;
		currBitmap = null;
		hasPair = false;
		eligible = false;
		currFrameNanos = 0;
		width = w;
		height = h;
		diffA = new int[w * h];
		diffB = new int[w * h];
		uploadedPairId = -1;
	}

	private Bitmap obtainBuffer(int w, int h) {
		for (int i = 0; i < pool.size(); i++) {
			Bitmap b = pool.get(i);
			if (b != prevBitmap && b != currBitmap && b.getWidth() == w && b.getHeight() == h) {
				return b;
			}
		}
		Bitmap created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
		pool.add(created);
		return created;
	}

	private static float meanAbsDiff(int[] a, int[] b) {
		long sum = 0;
		int count = 0;
		// every 4th pixel is enough to tell a cut from ordinary motion
		for (int i = 0; i < a.length; i += 4) {
			int p = a[i];
			int q = b[i];
			int dr = ((p >> 16) & 0xff) - ((q >> 16) & 0xff);
			int dg = ((p >> 8) & 0xff) - ((q >> 8) & 0xff);
			int db = (p & 0xff) - (q & 0xff);
			sum += Math.abs(dr) + Math.abs(dg) + Math.abs(db);
			count += 3;
		}
		return count == 0 ? 0f : (float) sum / count;
	}

	/** Time between two presented frames: the display refresh, or the configured maximum if slower. */
	private long presentIntervalNanos() {
		final int fps = maxFps;
		if (fps <= 0) {
			return displayIntervalNanos;
		}
		return Math.max(displayIntervalNanos, 1_000_000_000L / fps);
	}

	/**
	 * @return true if the game already produces frames about as fast as they
	 * can be presented, so interpolating would only add latency
	 */
	private boolean noBenefit() {
		final long present = presentIntervalNanos();
		return intervalNanos <= present + present / 10;
	}

	private static long readDisplayIntervalNanos() {
		try {
			Context context = ContextHolder.getAppContext();
			if (context != null) {
				WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
				Display display = wm == null ? null : wm.getDefaultDisplay();
				float hz = display == null ? 0f : display.getRefreshRate();
				if (hz > 20f) {
					return (long) (1_000_000_000f / hz);
				}
			}
		} catch (Throwable ignored) {
		}
		return DEFAULT_DISPLAY_INTERVAL_NANOS;
	}
}
