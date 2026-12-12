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
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import javax.microedition.util.ContextHolder;

/**
 * Bridge to the native RIFE (ncnn) frame interpolator.
 * <p>
 * The native library and the model files are optional: when either is missing
 * every method degrades to "not available" and {@link FrameInterpolator} falls
 * back to showing the untouched game frames.
 */
public final class RifeNative {
	private static final String TAG = RifeNative.class.getName();
	private static final String LIB_NAME = "j2merife";
	private static final String ASSET_DIR = "rife/";
	private static final String PARAM_NAME = "flownet.param";
	private static final String BIN_NAME = "flownet.bin";

	private static final boolean LIBRARY_LOADED;

	private static boolean initialized;
	private static boolean failed;
	private static String lastError = "";

	static {
		boolean loaded;
		try {
			System.loadLibrary(LIB_NAME);
			loaded = true;
		} catch (Throwable t) {
			Log.w(TAG, "native library is not available: " + t);
			lastError = "native library is not in this build";
			loaded = false;
		}
		LIBRARY_LOADED = loaded;
	}

	/**
	 * @return why {@link #init()} failed, empty if it did not
	 */
	public static synchronized String getLastError() {
		return lastError;
	}

	private RifeNative() {
	}

	/**
	 * @return true if the native library was loaded and the model was initialized
	 */
	public static boolean isAvailable() {
		return LIBRARY_LOADED && initialized;
	}

	/**
	 * Loads the model. Must be called before {@link #interpolate}.
	 *
	 * @return true if the model is ready
	 */
	public static synchronized boolean init() {
		if (initialized) {
			return true;
		}
		if (!LIBRARY_LOADED || failed) {
			return false;
		}
		try {
			File dir = prepareModelDir();
			if (dir == null) {
				lastError = "model files are not in this build";
				failed = true;
				return false;
			}
			int threads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
			boolean ok = nativeInit(new File(dir, PARAM_NAME).getAbsolutePath(),
					new File(dir, BIN_NAME).getAbsolutePath(), threads);
			if (!ok) {
				Log.w(TAG, "model initialization failed");
				lastError = "model failed to load";
				failed = true;
			}
			initialized = ok;
			return ok;
		} catch (Throwable t) {
			Log.e(TAG, "init failed", t);
			lastError = String.valueOf(t);
			failed = true;
			return false;
		}
	}

	public static synchronized void release() {
		if (initialized) {
			nativeRelease();
			initialized = false;
		}
	}

	/**
	 * Interpolates a frame between two ARGB_8888 frames.
	 *
	 * @param prev   previous frame pixels, {@code width * height} entries
	 * @param curr   current frame pixels, {@code width * height} entries
	 * @param width  frame width
	 * @param height frame height
	 * @param t      position between the frames, in (0, 1)
	 * @param out    receives the interpolated frame, {@code width * height} entries
	 * @return true on success
	 */
	public static boolean interpolate(int[] prev, int[] curr, int width, int height, float t, int[] out) {
		if (!isAvailable()) {
			return false;
		}
		try {
			return nativeInterpolate(prev, curr, width, height, t, out);
		} catch (Throwable e) {
			Log.e(TAG, "interpolation failed", e);
			return false;
		}
	}

	private static File prepareModelDir() {
		Context context = ContextHolder.getAppContext();
		if (context == null) {
			return null;
		}
		File dir = new File(context.getFilesDir(), "rife");
		if (!dir.isDirectory() && !dir.mkdirs()) {
			return null;
		}
		for (String name : new String[]{PARAM_NAME, BIN_NAME}) {
			File file = new File(dir, name);
			if (file.isFile() && file.length() > 0) {
				continue;
			}
			try (InputStream in = context.getAssets().open(ASSET_DIR + name);
				 OutputStream out = new FileOutputStream(file)) {
				byte[] buffer = new byte[8192];
				int read;
				while ((read = in.read(buffer)) > 0) {
					out.write(buffer, 0, read);
				}
			} catch (IOException e) {
				Log.w(TAG, "model file is missing: " + ASSET_DIR + name);
				return null;
			}
		}
		return dir;
	}

	private static native boolean nativeInit(String paramPath, String binPath, int threads);

	private static native boolean nativeInterpolate(int[] prev, int[] curr, int width, int height,
													float timestep, int[] out);

	private static native void nativeRelease();
}
