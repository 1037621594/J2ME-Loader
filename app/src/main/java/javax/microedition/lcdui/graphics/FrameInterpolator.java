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
 * two of them and, when asked for a frame to display, returns either one of
 * them or a frame interpolated by RIFE ({@link RifeNative}) at the position
 * matching the time elapsed since the newest game frame.
 * <p>
 * Threading: {@link #onNewFrame(Bitmap)} is called from the game thread,
 * {@link #getFrame(long)} from the GL thread, and the interpolation itself
 * runs on a dedicated worker thread. Frames handed out to the renderer are
 * never written to again, so no locking is needed around the upload.
 */
public class FrameInterpolator {
	private static final String TAG = FrameInterpolator.class.getName();

	public static final int MODE_OFF = 0;
	public static final int MODE_RIFE = 1;

	/** Mean absolute pixel difference (0..255) above which a cut is assumed. */
	private static final float SCENE_CUT_THRESHOLD = 24f;
	/** Mean absolute pixel difference below which the picture is considered static. */
	private static final float STATIC_THRESHOLD = 0.35f;
	/** How far the cached interpolated frame may be from the requested position. */
	private static final float RESULT_TOLERANCE = 0.08f;
	/** Positions closer than this to an endpoint are served by the endpoint itself. */
	private static final float EDGE_EPSILON = 0.02f;
	/**
	 * Sum of per-channel differences below which an interpolated pixel is
	 * snapped back to the closest real pixel, which keeps the hard edges of
	 * pixel art from being smeared by the neural network.
	 */
	private static final int PIXEL_SNAP_THRESHOLD = 24;
	private static final long MIN_INTERVAL_NANOS = 8_000_000L;
	private static final long MAX_INTERVAL_NANOS = 100_000_000L;
	private static final long DEFAULT_DISPLAY_INTERVAL_NANOS = 16_666_667L;

	private final Object frameLock = new Object();
	private final Object jobLock = new Object();
	private final Object resultLock = new Object();

	private volatile int mode = MODE_OFF;

	// guarded by frameLock
	private final List<Bitmap> pool = new ArrayList<>(4);
	private Bitmap prevBitmap;
	private Bitmap currBitmap;
	private int width;
	private int height;
	private boolean hasPair;
	private boolean sceneCut;
	private boolean staticFrame;
	private long currFrameNanos;
	private long intervalNanos = 33_000_000L;
	private int[] diffA;
	private int[] diffB;
	/** Bitmap most recently handed to the renderer; never reused for a new frame. */
	private volatile Bitmap handedOut;
	private volatile long pairId;

	// worker job, written by the renderer thread, read by the worker
	private int[] jobPrev;
	private int[] jobCurr;
	private int jobWidth;
	private int jobHeight;
	private float jobTimestep;
	private long jobPairId;
	private boolean jobPending;
	private volatile boolean busy;

	// published result, guarded by resultLock
	private int[] outA;
	private int[] outB;
	private Result result;

	// renderer thread only
	private Bitmap displayBitmap;

	private final Thread worker;
	private volatile boolean running = true;
	private boolean modelRequested;
	private volatile boolean pixelSnap = true;
	private final long displayIntervalNanos;

	public FrameInterpolator() {
		displayIntervalNanos = readDisplayIntervalNanos();
		worker = new Thread(this::run, "FrameInterpolator");
		worker.setDaemon(true);
		worker.setPriority(Thread.NORM_PRIORITY - 1);
		worker.start();
	}

	public void setMode(int mode) {
		this.mode = mode == MODE_RIFE ? MODE_RIFE : MODE_OFF;
	}

	public int getMode() {
		return mode;
	}

	public void setPixelSnap(boolean pixelSnap) {
		this.pixelSnap = pixelSnap;
	}

	public boolean isPixelSnap() {
		return pixelSnap;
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

			Bitmap target = obtainBuffer(w, h);
			new android.graphics.Canvas(target).drawBitmap(source, 0, 0, null);

			prevBitmap = currBitmap;
			currBitmap = target;

			final long now = System.nanoTime();
			if (prevBitmap != null) {
				hasPair = true;
				float diff = meanAbsDiff(prevBitmap, currBitmap, w, h);
				sceneCut = diff > SCENE_CUT_THRESHOLD;
				staticFrame = diff < STATIC_THRESHOLD;
			} else {
				hasPair = false;
				sceneCut = false;
				staticFrame = false;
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
	 * Returns the frame that should be displayed at the given moment.
	 *
	 * @param nowNanos current time, {@link System#nanoTime()}
	 * @return the frame to display, or null when the renderer should use the
	 * untouched game frame
	 */
	public Bitmap getFrame(long nowNanos) {
		if (mode == MODE_OFF) {
			return null;
		}
		synchronized (frameLock) {
			if (!hasPair || sceneCut || staticFrame || noBenefit()) {
				return null;
			}

			long elapsed = nowNanos - currFrameNanos;
			if (elapsed < 0) {
				elapsed = 0;
			}
			float t = intervalNanos > 0 ? (float) elapsed / intervalNanos : 1f;
			if (t >= 1f - EDGE_EPSILON) {
				return null;
			}

			Bitmap frame;
			if (t <= EDGE_EPSILON) {
				frame = prevBitmap;
			} else {
				Bitmap interpolated = copyResult(t);
				if (interpolated != null) {
					frame = interpolated;
				} else {
					submitJob(t);
					frame = t < 0.5f ? prevBitmap : currBitmap;
				}
			}

			if (frame == null) {
				return null;
			}
			handedOut = frame;
			return frame;
		}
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
			if (!hasPair || sceneCut || staticFrame || noBenefit()) {
				return false;
			}
			long elapsed = nowNanos - currFrameNanos;
			return intervalNanos > 0 && elapsed >= 0 && elapsed < intervalNanos;
		}
	}

	public void release() {
		running = false;
		synchronized (jobLock) {
			jobLock.notifyAll();
		}
		worker.interrupt();
		synchronized (frameLock) {
			pool.clear();
			prevBitmap = null;
			currBitmap = null;
			handedOut = null;
			hasPair = false;
			width = 0;
			height = 0;
		}
	}

	private void reset(int w, int h) {
		pool.clear();
		prevBitmap = null;
		currBitmap = null;
		handedOut = null;
		hasPair = false;
		sceneCut = false;
		staticFrame = false;
		currFrameNanos = 0;
		width = w;
		height = h;
		diffA = new int[w * h];
		diffB = new int[w * h];
	}

	private Bitmap obtainBuffer(int w, int h) {
		for (int i = 0; i < pool.size(); i++) {
			Bitmap b = pool.get(i);
			if (b != prevBitmap && b != currBitmap && b != handedOut
					&& b.getWidth() == w && b.getHeight() == h) {
				return b;
			}
		}
		Bitmap created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
		pool.add(created);
		return created;
	}

	private float meanAbsDiff(Bitmap a, Bitmap b, int w, int h) {
		if (diffA == null || diffA.length != w * h) {
			diffA = new int[w * h];
			diffB = new int[w * h];
		}
		a.getPixels(diffA, 0, w, 0, 0, w, h);
		b.getPixels(diffB, 0, w, 0, 0, w, h);

		long sum = 0;
		int count = 0;
		// every 4th pixel is enough to tell a cut from ordinary motion
		for (int i = 0; i < diffA.length; i += 4) {
			int p = diffA[i];
			int q = diffB[i];
			int dr = ((p >> 16) & 0xff) - ((q >> 16) & 0xff);
			int dg = ((p >> 8) & 0xff) - ((q >> 8) & 0xff);
			int db = (p & 0xff) - (q & 0xff);
			sum += Math.abs(dr) + Math.abs(dg) + Math.abs(db);
			count += 3;
		}
		return count == 0 ? 0f : (float) sum / count;
	}

	private void submitJob(float t) {
		if (busy) {
			return;
		}
		final int w = width;
		final int h = height;
		final int size = w * h;
		if (jobPrev == null || jobPrev.length != size) {
			jobPrev = new int[size];
			jobCurr = new int[size];
		}
		if (outA == null || outA.length != size) {
			synchronized (resultLock) {
				outA = new int[size];
				outB = new int[size];
				result = null;
			}
		}
		prevBitmap.getPixels(jobPrev, 0, w, 0, 0, w, h);
		currBitmap.getPixels(jobCurr, 0, w, 0, 0, w, h);

		synchronized (jobLock) {
			jobWidth = w;
			jobHeight = h;
			jobTimestep = t;
			jobPairId = pairId;
			jobPending = true;
			busy = true;
			jobLock.notifyAll();
		}
	}

	/**
	 * Copies the published interpolation result into the display bitmap, if it
	 * belongs to the current frame pair and is close enough to the requested
	 * position. Reading, validating and copying happen under the same lock, so
	 * the worker can never recycle the buffer while it is being copied.
	 *
	 * @return the bitmap to display, or null if there is no usable result
	 */
	private Bitmap copyResult(float t) {
		synchronized (resultLock) {
			Result r = result;
			if (r == null || r.pairId != pairId || Math.abs(r.t - t) > RESULT_TOLERANCE) {
				return null;
			}
			if (displayBitmap == null
					|| displayBitmap.getWidth() != width || displayBitmap.getHeight() != height) {
				displayBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
			}
			displayBitmap.setPixels(r.pixels, 0, width, 0, 0, width, height);
			return displayBitmap;
		}
	}

	private void run() {
		while (running) {
			float t;
			long id;
			int w;
			int h;
			int[] prev;
			int[] curr;
			synchronized (jobLock) {
				while (!jobPending && running) {
					try {
						jobLock.wait();
					} catch (InterruptedException e) {
						return;
					}
				}
				if (!running) {
					return;
				}
				jobPending = false;
				t = jobTimestep;
				id = jobPairId;
				w = jobWidth;
				h = jobHeight;
				prev = jobPrev;
				curr = jobCurr;
			}

			int[] out;
			synchronized (resultLock) {
				out = (result != null && result.pixels == outA) ? outB : outA;
			}

			if (!modelRequested) {
				modelRequested = true;
				if (!RifeNative.init()) {
					Log.w(TAG, "RIFE is not available, frame generation disabled");
					mode = MODE_OFF;
					busy = false;
					continue;
				}
			}

			boolean ok = RifeNative.interpolate(prev, curr, w, h, t, out);
			if (ok) {
				if (pixelSnap) {
					snapToRealPixels(prev, curr, out);
				}
				synchronized (resultLock) {
					result = new Result(out, t, id);
				}
			}
			busy = false;
		}
	}

	/**
	 * @return true if the game already produces frames at least as fast as the
	 * display refreshes, so interpolating would only add latency
	 */
	private boolean noBenefit() {
		return intervalNanos <= displayIntervalNanos + displayIntervalNanos / 10;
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

	/**
	 * Snaps every interpolated pixel back to the closest of the two real pixels
	 * it was generated from, unless it differs from both of them noticeably.
	 * This keeps the hard edges of pixel art intact.
	 */
	private static void snapToRealPixels(int[] prev, int[] curr, int[] out) {
		for (int i = 0; i < out.length; i++) {
			int o = out[i];
			int p = prev[i];
			int c = curr[i];
			int dp = channelDiff(o, p);
			int dc = channelDiff(o, c);
			if (dp <= PIXEL_SNAP_THRESHOLD && dp <= dc) {
				out[i] = p;
			} else if (dc <= PIXEL_SNAP_THRESHOLD) {
				out[i] = c;
			}
		}
	}

	private static int channelDiff(int a, int b) {
		int dr = ((a >> 16) & 0xff) - ((b >> 16) & 0xff);
		int dg = ((a >> 8) & 0xff) - ((b >> 8) & 0xff);
		int db = (a & 0xff) - (b & 0xff);
		return Math.abs(dr) + Math.abs(dg) + Math.abs(db);
	}

	private static final class Result {
		final int[] pixels;
		final float t;
		final long pairId;

		Result(int[] pixels, float t, long pairId) {
			this.pixels = pixels;
			this.t = t;
			this.pairId = pairId;
		}
	}
}
