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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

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
 * Rendering and other GL methods run on the GL thread; motion estimation runs
 * on a single worker which keeps only the newest pending frame pair.
 */
public class FrameInterpolator {
	private static final String TAG = FrameInterpolator.class.getName();

	public static final int MODE_OFF = 0;
	public static final int MODE_GPU = 1;

	private static final int PIXEL_POOL_SIZE = 5;
	/** Positions closer than this to the current frame are served by the game frame itself. */
	private static final float EDGE_EPSILON = 0.02f;
	private static final long MIN_INTERVAL_NANOS = 8_000_000L;
	private static final long MAX_INTERVAL_NANOS = 200_000_000L;
	private static final long DEFAULT_DISPLAY_INTERVAL_NANOS = 16_666_667L;
	private static final long AUTO_SCALE_UP_NANOS = 5_000_000_000L;
	private static final int SLOW_FRAME_LIMIT = 3;

	/** Called when frame generation turns itself off because the GPU path cannot run. */
	public interface UnavailableListener {
		void onUnavailable(String reason);
	}

	private final Object frameLock = new Object();
	private final Paint snapshotPaint = new Paint();
	private final android.graphics.Canvas snapshotCanvas = new android.graphics.Canvas();
	private final Thread motionThread;
	private final AtomicLong snapshotNanos = new AtomicLong();
	private final AtomicLong snapshotCount = new AtomicLong();
	private final AtomicLong motionNanos = new AtomicLong();
	private final AtomicLong motionCount = new AtomicLong();
	private final AtomicLong drawNanos = new AtomicLong();
	private final AtomicLong drawCount = new AtomicLong();
	private volatile boolean timingEnabled;

	private volatile int mode = MODE_OFF;
	private volatile boolean pixelSnap = true;
	private volatile int blockSize = 8;
	private volatile int scale;
	private volatile int autoScaleCap = 4;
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
	private int pairScale = 4;
	private PixelBuffer[] pixelPool;
	private PixelBuffer prevPixels;
	private PixelBuffer currPixels;
	private MotionTask pendingMotion;
	private MotionResult motionResult;
	private boolean released;

	public static final class Timing {
		public final float snapshotMs;
		public final float motionMs;
		public final float drawMs;
		public final int outputScale;

		Timing(float snapshotMs, float motionMs, float drawMs, int outputScale) {
			this.snapshotMs = snapshotMs;
			this.motionMs = motionMs;
			this.drawMs = drawMs;
			this.outputScale = outputScale;
		}
	}

	private static final class PixelBuffer {
		final int[] pixels;
		int users;

		PixelBuffer(int size) {
			pixels = new int[size];
		}
	}

	private static final class MotionTask {
		final long pairId;
		final PixelBuffer previous;
		final PixelBuffer current;
		final int width;
		final int height;
		final int blockSize;
		final int scale;

		MotionTask(long pairId, PixelBuffer previous, PixelBuffer current,
				int width, int height, int blockSize, int scale) {
			this.pairId = pairId;
			this.previous = previous;
			this.current = current;
			this.width = width;
			this.height = height;
			this.blockSize = blockSize;
			this.scale = scale;
		}
	}

	private static final class MotionResult {
		final long pairId;
		final ByteBuffer field;

		MotionResult(long pairId, ByteBuffer field) {
			this.pairId = pairId;
			this.field = field;
		}
	}

	// GL thread only, guarded by frameLock
	private GpuFrameGen gpu;
	private long uploadedPairId = -1;

	// main thread only
	private long nextPresentNanos;

	// GL thread only
	private long lastGeneratedNanos;
	private long lastGeneratedPair = -1;
	private long scaleStableSince;
	private int slowFrames;

	public FrameInterpolator() {
		snapshotPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
		snapshotPaint.setFilterBitmap(false);
		displayIntervalNanos = readDisplayIntervalNanos();
		motionThread = new Thread(this::motionLoop, "FrameGenMotion");
		motionThread.setDaemon(true);
		motionThread.start();
	}

	public void setUnavailableListener(UnavailableListener listener) {
		this.unavailableListener = listener;
	}

	public void setMode(int mode) {
		this.mode = mode == MODE_GPU ? MODE_GPU : MODE_OFF;
		if (this.mode == MODE_OFF) {
			synchronized (frameLock) {
				discardMotionLocked();
			}
		}
	}

	public int getMode() {
		return mode;
	}

	public void setTimingEnabled(boolean enabled) {
		timingEnabled = enabled;
		if (!enabled) consumeTiming();
	}

	/** Returns and resets the average timings since the previous call. */
	public Timing consumeTiming() {
		int outputScale;
		synchronized (frameLock) {
			outputScale = gpu == null ? 0 : gpu.outputScale();
		}
		return new Timing(averageMillis(snapshotNanos, snapshotCount),
				averageMillis(motionNanos, motionCount),
				averageMillis(drawNanos, drawCount), outputScale);
	}

	private static float averageMillis(AtomicLong nanos, AtomicLong count) {
		long total = nanos.getAndSet(0);
		long samples = count.getAndSet(0);
		return samples == 0 ? 0f : (float) (total / 1e6 / samples);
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
		nextPresentNanos = 0;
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
		long timingStart = timingEnabled ? System.nanoTime() : 0;
		final int w = source.getWidth();
		final int h = source.getHeight();
		if (w <= 0 || h <= 0) {
			return;
		}
		synchronized (frameLock) {
			if (released || mode == MODE_OFF) return;
			if (w != width || h != height) {
				reset(w, h);
			}

			final long now = System.nanoTime();
			Bitmap target = obtainBuffer(w, h);
			target.setDensity(source.getDensity());
			snapshotCanvas.setBitmap(target);
			snapshotCanvas.drawBitmap(source, 0, 0, snapshotPaint);
			snapshotCanvas.setBitmap(null);

			PixelBuffer targetPixels = obtainPixels();
			if (targetPixels != null) {
				target.getPixels(targetPixels.pixels, 0, w, 0, 0, w, h);
			}
			prevBitmap = currBitmap;
			currBitmap = target;
			prevPixels = currPixels;
			currPixels = targetPixels;

			if (currFrameNanos != 0) {
				long delta = now - currFrameNanos;
				if (delta > MIN_INTERVAL_NANOS && delta < MAX_INTERVAL_NANOS) {
					intervalNanos = (intervalNanos * 3 + delta) / 4;
				}
			}
			currFrameNanos = now;
			pairId++;
			if (prevBitmap != null && prevPixels != null && currPixels != null) {
				hasPair = true;
				pairScale = scale == 0 ? autoScaleCap : scale;
				eligible = !noBenefit();
				if (eligible) {
					queueMotionLocked();
				} else {
					discardMotionLocked();
				}
			} else {
				hasPair = false;
				eligible = false;
				discardMotionLocked();
			}
			if (timingStart != 0) {
				snapshotNanos.addAndGet(System.nanoTime() - timingStart);
				snapshotCount.incrementAndGet();
			}
		}
	}

	/**
	 * Draws the frame for the given moment into the interpolation texture. GL thread.
	 *
	 * @param nowNanos   current time, {@link System#nanoTime()}
	 * @param filter use linear filtering when displaying the result
	 * @return false when the renderer should upload the untouched game frame
	 */
	public boolean render(long nowNanos, boolean filter, int mainProgram, int viewportWidth, int viewportHeight) {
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
			if (uploadedPairId != pairId) {
				if (gpu.configure(blockSize, pairScale, scale == 0)) {
					uploadedPairId = -1;
				}
				if (!gpu.setFrames(prevBitmap, currBitmap, uploadedPairId == pairId - 1)) {
					return fail();
				}
				uploadedPairId = pairId;
			}
			if (!gpu.hasMotion()) {
				if (motionResult == null || motionResult.pairId != pairId) {
					return false;
				}
				if (!gpu.uploadMotion(motionResult.field)) {
					return fail();
				}
				motionResult = null;
				frameLock.notifyAll();
			}
			g = gpu;
			renderingPair = pairId;
		}
		final float position;
		synchronized (frameLock) {
			if (mode == MODE_OFF || renderingPair != pairId) return false;
			position = (float) (System.nanoTime() - currFrameNanos) / intervalNanos;
		}
		if (position >= 1f - EDGE_EPSILON) return false;
		long drawStart = timingEnabled ? System.nanoTime() : 0;
		boolean drawn = g.draw(position, pixelSnap, mainProgram, viewportWidth, viewportHeight);
		if (drawStart != 0) {
			drawNanos.addAndGet(System.nanoTime() - drawStart);
			drawCount.incrementAndGet();
		}
		if (drawn) {
			updateAutoScale(System.nanoTime(), renderingPair);
		}
		return drawn;
	}

	public int getOutputTexture() {
		return gpu.outputTexture();
	}

	/** Returns the already uploaded latest game frame, or 0 when it is not available. */
	public int getCurrentTexture() {
		synchronized (frameLock) {
			return gpu != null && uploadedPairId == pairId ? gpu.currentTexture() : 0;
		}
	}

	public long getCurrentFrameId() {
		synchronized (frameLock) {
			return pairId;
		}
	}

	public int getOutputWidth() {
		return gpu.outputWidth();
	}

	public int getOutputHeight() {
		return gpu.outputHeight();
	}

	private boolean fail() {
		discardMotionLocked();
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
		long interval = presentIntervalNanos();
		if (nextPresentNanos == 0) {
			nextPresentNanos = nowNanos;
		} else if (nowNanos - nextPresentNanos >= interval) {
			// Do not try to catch up with a burst after a pause or a stalled frame.
			nextPresentNanos = nowNanos;
		}
		if (nowNanos < nextPresentNanos) {
			return false;
		}
		nextPresentNanos += interval;
		return true;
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
			released = true;
			discardMotionLocked();
			pool.clear();
			prevBitmap = null;
			currBitmap = null;
			prevPixels = null;
			currPixels = null;
			pixelPool = null;
			hasPair = false;
			width = 0;
			height = 0;
			frameLock.notifyAll();
		}
	}

	private void reset(int w, int h) {
		discardMotionLocked();
		pool.clear();
		prevBitmap = null;
		currBitmap = null;
		prevPixels = null;
		currPixels = null;
		hasPair = false;
		eligible = false;
		currFrameNanos = 0;
		width = w;
		height = h;
		pixelPool = new PixelBuffer[PIXEL_POOL_SIZE];
		for (int i = 0; i < pixelPool.length; i++) {
			pixelPool[i] = new PixelBuffer(w * h);
		}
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

	private void updateAutoScale(long now, long renderingPair) {
		if (scale != 0) {
			lastGeneratedPair = renderingPair;
			lastGeneratedNanos = now;
			return;
		}
		boolean scaleChanged = false;
		if (lastGeneratedPair == renderingPair && lastGeneratedNanos != 0) {
			long delta = now - lastGeneratedNanos;
			long present = presentIntervalNanos();
			if (delta > present + present * 4 / 5) {
				slowFrames++;
				scaleStableSince = now;
			} else {
				slowFrames = 0;
			}
		}
		if (slowFrames >= SLOW_FRAME_LIMIT && autoScaleCap > 1) {
			autoScaleCap /= 2;
			slowFrames = 0;
			scaleStableSince = now;
			scaleChanged = true;
			Log.i(TAG, "Auto scale reduced to " + autoScaleCap + "x");
		} else if (autoScaleCap < 4) {
			if (scaleStableSince == 0) scaleStableSince = now;
			if (now - scaleStableSince >= AUTO_SCALE_UP_NANOS) {
				autoScaleCap *= 2;
				slowFrames = 0;
				scaleStableSince = now;
				scaleChanged = true;
				Log.i(TAG, "Auto scale raised to " + autoScaleCap + "x");
			}
		} else {
			scaleStableSince = now;
		}
		lastGeneratedPair = renderingPair;
		lastGeneratedNanos = scaleChanged ? 0 : now;
	}

	private PixelBuffer obtainPixels() {
		for (PixelBuffer buffer : pixelPool) {
			if (buffer != currPixels && buffer.users == 0) {
				return buffer;
			}
		}
		return null;
	}

	private void queueMotionLocked() {
		discardMotionLocked();
		MotionTask task = new MotionTask(pairId, prevPixels, currPixels,
				width, height, blockSize, pairScale);
		task.previous.users++;
		task.current.users++;
		pendingMotion = task;
		frameLock.notifyAll();
	}

	private void discardMotionLocked() {
		if (pendingMotion != null) {
			releaseTask(pendingMotion);
			pendingMotion = null;
		}
		motionResult = null;
		frameLock.notifyAll();
	}

	private static void releaseTask(MotionTask task) {
		task.previous.users--;
		task.current.users--;
	}

	private void motionLoop() {
		RegionMotion motion = null;
		int motionWidth = 0;
		int motionHeight = 0;
		while (true) {
			MotionTask task;
			synchronized (frameLock) {
				while (!released && (pendingMotion == null || motionResult != null)) {
					try {
						frameLock.wait();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}
				}
				if (released) return;
				task = pendingMotion;
				pendingMotion = null;
			}

			long estimateStart = timingEnabled ? System.nanoTime() : 0;
			RegionMotion.Estimate estimate = null;
			try {
				if (motion == null || motionWidth != task.width || motionHeight != task.height) {
					motion = new RegionMotion(task.width, task.height);
					motionWidth = task.width;
					motionHeight = task.height;
				}
				estimate = motion.estimate(task.previous.pixels, task.current.pixels,
						task.blockSize, task.scale);
			} catch (Throwable t) {
				Log.w(TAG, "Motion estimation failed", t);
			}
			if (estimateStart != 0) {
				motionNanos.addAndGet(System.nanoTime() - estimateStart);
				motionCount.incrementAndGet();
			}
			synchronized (frameLock) {
				releaseTask(task);
				if (!released && mode != MODE_OFF && task.pairId == pairId) {
					eligible = estimate != null && estimate.eligible && estimate.field != null;
					if (eligible) {
						motionResult = new MotionResult(task.pairId, estimate.field);
					}
				}
				frameLock.notifyAll();
			}
		}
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
