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

import android.graphics.Bitmap;
import android.opengl.GLUtils;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import static android.opengl.GLES20.*;

/**
 * Motion compensated frame interpolation on the GPU (OpenGL ES 2.0).
 * <p>
 * RegionMotion prepares a shared displacement and coverage map per frame pair.
 * The warp pass moves each accepted region as a unit, using real background
 * pixels where the moving foreground no longer covers the destination.
 * The renderer samples the output texture directly at its actual resolution.
 * <p>
 * All methods must be called on the GL thread. Every method that touches the GL
 * state restores what it changed, so the caller can keep relying on the bound
 * program, texture and framebuffer.
 */
final class GpuFrameGen {
	private static final String TAG = GpuFrameGen.class.getName();

	private static final int DEFAULT_BLOCK = 8;
	private static final long AUTO_PIXEL_LIMIT = 1920L * 1080;
	private static final long MANUAL_PIXEL_LIMIT = 3840L * 2160;
	/** Attribute location of the quad position, chosen to stay away from the usual 0 and 1. */
	private static final int ATTR_POS = 2;

	private static final String VERTEX =
			"attribute vec2 aPos;\n"
					+ "void main() {\n"
					+ "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
					+ "}\n";

	private static final String FRAGMENT_WARP =
			"#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
			+ "precision highp float;\n"
			+ "#else\n"
			+ "precision mediump float;\n"
			+ "#endif\n"
			+ "uniform sampler2D uPrev;\n"
			+ "uniform sampler2D uCurr;\n"
			+ "uniform sampler2D uField;\n"
			+ "uniform vec2 uSize;\n"
			+ "uniform float uScale;\n"
			+ "uniform float uInvScale;\n"
			+ "uniform float uT;\n"
			+ "uniform float uSnap;\n"
			+ "vec4 lookup(vec2 pixel) {\n"
			+ "    return floor(texture2D(uField, (pixel + 0.5) / uSize) * 255.0 + 0.5);\n"
			+ "}\n"
			+ "bool inside(vec2 pixel) {\n"
			+ "    return all(greaterThanEqual(pixel, vec2(0.0))) && all(lessThan(pixel, uSize));\n"
			+ "}\n"
			+ "void main() {\n"
			+ "    vec2 outputPixel = floor(gl_FragCoord.xy);\n"
			+ "    vec2 pixel = floor(outputPixel * uInvScale);\n"
			+ "    vec2 uv = (pixel + 0.5) / uSize;\n"
			+ "    vec4 field = lookup(pixel);\n"
			+ "    vec4 original = uT < 0.5 ? texture2D(uPrev, uv) : texture2D(uCurr, uv);\n"
			+ "    if (field.r == 0.0) {\n"
			+ "        gl_FragColor = original;\n"
			+ "        return;\n"
			+ "    }\n"
			+ "    vec2 motion = field.rg - 128.0;\n"
			+ "    vec2 shift = sign(motion) * floor(abs(motion) * uT * uScale + 0.5);\n"
			+ "    vec2 previous = floor((outputPixel - shift) * uInvScale);\n"
			+ "    vec2 current = previous + motion;\n"
			+ "    if (field.a == 4.0) {\n"
			+ "        if (!inside(previous) && !inside(current)) {\n"
			+ "            gl_FragColor = original;\n"
			+ "            return;\n"
			+ "        }\n"
			+ "        if (!inside(previous)) {\n"
			+ "            gl_FragColor = texture2D(uCurr, (current + 0.5) / uSize);\n"
			+ "            return;\n"
			+ "        }\n"
			+ "        if (!inside(current)) {\n"
			+ "            gl_FragColor = texture2D(uPrev, (previous + 0.5) / uSize);\n"
			+ "            return;\n"
			+ "        }\n"
			+ "    } else {\n"
			+ "        vec4 source = lookup(previous);\n"
			+ "        if (!inside(previous) || any(notEqual(source.rg, field.rg)) || mod(source.a, 2.0) == 0.0) {\n"
			+ "            if (field.a == 1.0) original = texture2D(uCurr, uv);\n"
			+ "            if (field.a == 2.0) original = texture2D(uPrev, uv);\n"
			+ "            gl_FragColor = original;\n"
			+ "            return;\n"
			+ "        }\n"
			+ "    }\n"
			+ "    vec4 first = texture2D(uPrev, (previous + 0.5) / uSize);\n"
			+ "    vec4 second = texture2D(uCurr, (current + 0.5) / uSize);\n"
			+ "    gl_FragColor = uSnap > 0.5 ? (uT < 0.5 ? first : second) : mix(first, second, uT);\n"
			+ "}\n";

	private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4)
			.order(ByteOrder.nativeOrder()).asFloatBuffer();

	private boolean ready;
	private String error = "";

	private int warpProgram;
	private int uWarpPrev, uWarpCurr, uWarpField, uWarpSize, uWarpScale, uWarpInvScale;
	private int uWarpT, uWarpSnap;

	/** frame textures: [prevIndex] holds the previous game frame, the other one the current. */
	private final int[] frameTex = new int[2];
	private int prevIndex;
	private int fieldTex;
	private int outTex;
	private int outFbo;

	private int width;
	private int height;
	private int requestedScale;
	private boolean automaticScale;
	private int outputScale;
	private boolean hasFrames;
	private boolean fieldValid;
	private int blockSize = DEFAULT_BLOCK;

	private final int[] savedProgram = new int[1];
	private final int[] savedFbo = new int[1];
	private final int[] savedViewport = new int[4];
	private final int[] savedActive = new int[1];
	private final int[] savedTexture = new int[1];
	private final int[] ids = new int[1];

	GpuFrameGen() {
		quad.put(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f});
	}

	boolean isReady() {
		return ready;
	}

	String getError() {
		return error;
	}

	/**
	 * Sets the motion estimation block edge in pixels (8 = standard, 4 = fine).
	 *
	 * @return true if the size changed, so the current frame pair must be uploaded again
	 */
	boolean configure(int size, int scale, boolean automatic) {
		int normalized = size == 4 ? 4 : DEFAULT_BLOCK;
		if (normalized == blockSize && requestedScale == scale && automaticScale == automatic) {
			return false;
		}
		if (requestedScale != scale || automaticScale != automatic) {
			requestedScale = scale;
			automaticScale = automatic;
			outputScale = 0;
		}
		blockSize = normalized;
		hasFrames = false;
		fieldValid = false;
		return true;
	}

	/**
	 * Compiles the programs and creates the GL objects.
	 *
	 * @return false if the device cannot run the passes, see {@link #getError()}
	 */
	boolean init(boolean filter) {
		release();
		save();
		try {
			int vertex = compile(GL_VERTEX_SHADER, VERTEX);
			int warp = compile(GL_FRAGMENT_SHADER, FRAGMENT_WARP);
			if (vertex != 0 && warp != 0) {
				warpProgram = link(vertex, warp);
			}
			glDeleteShader(vertex);
			glDeleteShader(warp);
			if (vertex == 0 || warp == 0 || warpProgram == 0) {
				return fail("warp shader initialization failed");
			}

			uWarpPrev = glGetUniformLocation(warpProgram, "uPrev");
			uWarpCurr = glGetUniformLocation(warpProgram, "uCurr");
			uWarpField = glGetUniformLocation(warpProgram, "uField");
			uWarpSize = glGetUniformLocation(warpProgram, "uSize");
			uWarpScale = glGetUniformLocation(warpProgram, "uScale");
			uWarpInvScale = glGetUniformLocation(warpProgram, "uInvScale");
			uWarpT = glGetUniformLocation(warpProgram, "uT");
			uWarpSnap = glGetUniformLocation(warpProgram, "uSnap");
			glUseProgram(warpProgram);
			glUniform1i(uWarpPrev, 0);
			glUniform1i(uWarpCurr, 1);
			glUniform1i(uWarpField, 2);

			int[] textures = new int[4];
			glGenTextures(4, textures, 0);
			frameTex[0] = textures[0];
			frameTex[1] = textures[1];
			fieldTex = textures[2];
			outTex = textures[3];
			for (int texture : textures) {
				glBindTexture(GL_TEXTURE_2D, texture);
				int sampling = texture == outTex && filter ? GL_LINEAR : GL_NEAREST;
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, sampling);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, sampling);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
			}
			glGenFramebuffers(1, ids, 0);
			outFbo = ids[0];
			ready = glGetError() == GL_NO_ERROR;
			if (!ready) {
				return fail("GL error while creating resources");
			}
			Log.i(TAG, "GPU frame generation ready");
			return true;
		} finally {
			restore();
		}
	}

	/** The GL context was lost: every object is gone, nothing may be deleted. */
	void invalidate() {
		ready = false;
		hasFrames = false;
		fieldValid = false;
		width = 0;
		height = 0;
		outputScale = 0;
	}

	void release() {
		if (ready) {
			glDeleteProgram(warpProgram);
			glDeleteTextures(4, new int[]{frameTex[0], frameTex[1], fieldTex, outTex}, 0);
			glDeleteFramebuffers(1, ids, 0);
		}
		invalidate();
	}

	/**
	 * Uploads a new frame pair.
	 *
	 * @param consecutive true if {@code prev} is the frame that was uploaded as
	 *                    {@code curr} last time, so only one upload is needed
	 */
	boolean setFrames(Bitmap prev, Bitmap curr, boolean consecutive) {
		if (!ready) {
			return false;
		}
		save();
		try {
			if (prev.getWidth() != width || prev.getHeight() != height || outputScale == 0) {
				if (!allocate(prev.getWidth(), prev.getHeight())) {
					return false;
				}
				consecutive = false;
			}
			glActiveTexture(GL_TEXTURE0);
			if (consecutive && hasFrames) {
				prevIndex = 1 - prevIndex;
			} else {
				glBindTexture(GL_TEXTURE_2D, frameTex[prevIndex]);
				GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, prev);
			}
			glBindTexture(GL_TEXTURE_2D, frameTex[1 - prevIndex]);
			GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, curr);
			hasFrames = true;
			fieldValid = false;
			if (glGetError() != GL_NO_ERROR) {
				return fail("GL error while uploading frames");
			}
			return true;
		} finally {
			restore();
		}
	}

	boolean hasMotion() {
		return fieldValid;
	}

	boolean uploadMotion(ByteBuffer field) {
		if (fieldValid) return true;
		save();
		try {
			field.rewind();
			bindTexture(GL_TEXTURE0, fieldTex);
			glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, field);
			fieldValid = glGetError() == GL_NO_ERROR;
			return fieldValid;
		} finally {
			restore();
		}
	}

	int outputScale() {
		return outputScale;
	}

	int outputWidth() {
		return width * outputScale;
	}

	int outputHeight() {
		return height * outputScale;
	}

	int outputTexture() {
		return outTex;
	}

	int currentTexture() {
		return hasFrames ? frameTex[1 - prevIndex] : 0;
	}

	int previousTexture() {
		return hasFrames ? frameTex[prevIndex] : 0;
	}

	boolean draw(float t, boolean snap, int mainProgram, int viewportWidth, int viewportHeight) {
		if (!ready || !hasFrames || !fieldValid) {
			return false;
		}
		try {
			warp(t, snap);
			return true;
		} finally {
			// The caller owns the default framebuffer and its main program, so no GL queries are needed.
			glDisableVertexAttribArray(ATTR_POS);
			glActiveTexture(GL_TEXTURE0);
			glBindFramebuffer(GL_FRAMEBUFFER, 0);
			glViewport(0, 0, viewportWidth, viewportHeight);
			glUseProgram(mainProgram);
		}
	}

	private void warp(float t, boolean snap) {
		glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
		glViewport(0, 0, outputWidth(), outputHeight());
		glUseProgram(warpProgram);
		bindTexture(GL_TEXTURE0, frameTex[prevIndex]);
		bindTexture(GL_TEXTURE1, frameTex[1 - prevIndex]);
		bindTexture(GL_TEXTURE2, fieldTex);
		glUniform1f(uWarpT, t);
		glUniform1f(uWarpSnap, snap ? 1f : 0f);
		drawQuad();
	}

	private void drawQuad() {
		quad.rewind();
		glEnableVertexAttribArray(ATTR_POS);
		glVertexAttribPointer(ATTR_POS, 2, GL_FLOAT, false, 0, quad);
		glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
	}

	private static void bindTexture(int unit, int texture) {
		glActiveTexture(unit);
		glBindTexture(GL_TEXTURE_2D, texture);
	}

	private boolean allocate(int w, int h) {
		width = w;
		height = h;
		hasFrames = false;

		glActiveTexture(GL_TEXTURE0);
		glBindTexture(GL_TEXTURE_2D, fieldTex);
		glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
		if (glGetError() != GL_NO_ERROR) return fail("motion texture allocation failed");

		int[] viewport = new int[2];
		int[] precision = new int[1];
		int[] textureLimit = new int[1];
		glGetIntegerv(GL_MAX_TEXTURE_SIZE, textureLimit, 0);
		glGetIntegerv(GL_MAX_VIEWPORT_DIMS, viewport, 0);
		glGetShaderPrecisionFormat(GL_FRAGMENT_SHADER, GL_HIGH_FLOAT, new int[2], 0, precision, 0);
		int maxWidth = Math.min(textureLimit[0], viewport[0]);
		int maxHeight = Math.min(textureLimit[0], viewport[1]);
		int preferred = requestedScale == 0 ? 4 : requestedScale;
		long pixelLimit = automaticScale ? AUTO_PIXEL_LIMIT : MANUAL_PIXEL_LIMIT;
		if (glGetError() != GL_NO_ERROR || precision[0] < 16) preferred = 1;
		glBindTexture(GL_TEXTURE_2D, outTex);
		glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
		for (int scale = preferred; scale >= 1; scale /= 2) {
			if (w > maxWidth / scale || h > maxHeight / scale) continue;
			if (scale > 1 && (long) w * h * scale * scale > pixelLimit) continue;
			glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w * scale, h * scale, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
			if (glGetError() != GL_NO_ERROR) continue;
			glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, outTex, 0);
			int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
			if (glGetError() == GL_NO_ERROR && status == GL_FRAMEBUFFER_COMPLETE) {
				outputScale = scale;
				for (int texture : frameTex) {
					glBindTexture(GL_TEXTURE_2D, texture);
					glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
				}
				if (glGetError() != GL_NO_ERROR) return fail("frame texture allocation failed");
				glUseProgram(warpProgram);
				glUniform2f(uWarpSize, width, height);
				glUniform1f(uWarpScale, outputScale);
				glUniform1f(uWarpInvScale, 1f / outputScale);
				Log.i(TAG, "frame " + w + "x" + h + ", requested scale=" + requestedScale
						+ ", output " + outputWidth() + "x" + outputHeight() + " (" + scale + "x)");
				return true;
			}
		}
		return fail("framebuffer is not complete even at native resolution");
	}

	private int compile(int type, String source) {
		int shader = glCreateShader(type);
		glShaderSource(shader, source);
		glCompileShader(shader);
		int[] status = new int[1];
		glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0);
		if (status[0] == 0) {
			String log = glGetShaderInfoLog(shader);
			Log.e(TAG, "shader compile failed: " + log);
			error = "shader: " + log.trim();
			glDeleteShader(shader);
			return 0;
		}
		return shader;
	}

	private int link(int vertex, int fragment) {
		int program = glCreateProgram();
		glAttachShader(program, vertex);
		glAttachShader(program, fragment);
		glBindAttribLocation(program, ATTR_POS, "aPos");
		glLinkProgram(program);
		int[] status = new int[1];
		glGetProgramiv(program, GL_LINK_STATUS, status, 0);
		if (status[0] == 0) {
			String log = glGetProgramInfoLog(program);
			Log.e(TAG, "program link failed: " + log);
			error = "link: " + log.trim();
			glDeleteProgram(program);
			return 0;
		}
		return program;
	}

	private boolean fail(String reason) {
		if (error.isEmpty()) {
			error = reason;
		}
		Log.e(TAG, "GPU frame generation unavailable: " + error);
		return false;
	}

	private void save() {
		// errors left behind by unrelated code must not be mistaken for ours
		while (glGetError() != GL_NO_ERROR) {
			// drain
		}
		glGetIntegerv(GL_CURRENT_PROGRAM, savedProgram, 0);
		glGetIntegerv(GL_FRAMEBUFFER_BINDING, savedFbo, 0);
		glGetIntegerv(GL_VIEWPORT, savedViewport, 0);
		glGetIntegerv(GL_ACTIVE_TEXTURE, savedActive, 0);
		glActiveTexture(GL_TEXTURE0);
		glGetIntegerv(GL_TEXTURE_BINDING_2D, savedTexture, 0);
	}

	private void restore() {
		glDisableVertexAttribArray(ATTR_POS);
		glActiveTexture(GL_TEXTURE0);
		glBindTexture(GL_TEXTURE_2D, savedTexture[0]);
		glActiveTexture(savedActive[0]);
		glBindFramebuffer(GL_FRAMEBUFFER, savedFbo[0]);
		glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3]);
		glUseProgram(savedProgram[0]);
	}
}
