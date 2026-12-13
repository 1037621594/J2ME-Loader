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
 * Two passes, both drawing a full screen quad into a framebuffer object:
 * <ol>
 * <li>Motion estimation, once per pair of game frames: one fragment per
 * block (8x8 or 4x4 pixels) stores the forward and reverse displacements
 * in the RG and BA channels of a single texture.</li>
 * <li>Warp, once per presented frame: every pixel is fetched from both game
 * frames along the motion vector, scaled by the position {@code t} between
 * them. Pixels whose two fetches disagree (occlusions, wrong vectors) fall
 * back to the nearer game frame without motion.</li>
 * </ol>
 * The result is copied into the texture the renderer draws from, so scaling
 * filters and custom shaders keep working unchanged.
 * <p>
 * All methods must be called on the GL thread. Every method that touches the GL
 * state restores what it changed, so the caller can keep relying on the bound
 * program, texture and framebuffer.
 */
final class GpuFrameGen {
	private static final String TAG = GpuFrameGen.class.getName();

	private static final int DEFAULT_BLOCK = 8;
	/** Attribute location of the quad position, chosen to stay away from the usual 0 and 1. */
	private static final int ATTR_POS = 2;

	private static final String VERTEX =
			"attribute vec2 aPos;\n"
					+ "void main() {\n"
					+ "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
					+ "}\n";

	private static final String HEADER =
			"#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
			+ "precision highp float;\n"
			+ "#else\n"
			+ "precision mediump float;\n"
			+ "#endif\n"
			+ "uniform sampler2D uPrev;\n"
			+ "uniform sampler2D uCurr;\n"
			+ "uniform vec2 uSize;\n"
			+ "uniform float uBlock;\n"
			+ "vec4 fetch(sampler2D imageTex, vec2 pixel) {\n"
			+ "    return texture2D(imageTex, (pixel + 0.5) / uSize);\n"
			+ "}\n"
			+ "float difference(vec4 first, vec4 second) {\n"
			+ "    vec4 delta = abs(first - second);\n"
			+ "    return max(max(delta.r, delta.g), max(delta.b, delta.a));\n"
			+ "}\n"
			+ "bool inside(vec2 pixel) {\n"
			+ "    return all(greaterThanEqual(pixel, vec2(0.0))) && all(lessThan(pixel, uSize));\n"
			+ "}\n";

	private static final String FRAGMENT_ESTIMATE = HEADER
			+ "float sampleCost(sampler2D source, sampler2D target, vec2 pixel, vec2 motion) {\n"
			+ "    if (!inside(pixel)) return 0.0;\n"
			+ "    if (!inside(pixel + motion)) return 0.5;\n"
			+ "    return min(difference(fetch(source, pixel), fetch(target, pixel + motion)), 0.5);\n"
			+ "}\n"
			+ "float blockCost(sampler2D source, sampler2D target, vec2 origin, vec2 motion) {\n"
			+ "    float cost = 0.0;\n"
			+ "    for (int row = 0; row < 8; row++) {\n"
			+ "        if (float(row) >= uBlock) break;\n"
			+ "        for (int col = 0; col < 8; col++) {\n"
			+ "            if (float(col) >= uBlock) break;\n"
			+ "            cost += sampleCost(source, target, origin + vec2(float(col), float(row)), motion);\n"
			+ "        }\n"
			+ "    }\n"
			+ "    return cost / (uBlock * uBlock);\n"
			+ "}\n"
			+ "float coarseCost(sampler2D source, sampler2D target, vec2 origin, vec2 motion) {\n"
			+ "    float cost = 0.0;\n"
			+ "    for (int row = 0; row < 3; row++) {\n"
			+ "        for (int col = 0; col < 3; col++) {\n"
			+ "            vec2 cell = vec2(float(col), float(row));\n"
			+ "            vec2 offset = floor((cell + 0.25 + mod(cell.yx, 2.0) * 0.5) * (uBlock / 3.0));\n"
			+ "            cost += sampleCost(source, target, origin + offset, motion);\n"
			+ "        }\n"
			+ "    }\n"
			+ "    return cost / 9.0;\n"
			+ "}\n"
			+ "float penalty(vec2 motion) {\n"
			+ "    return 0.001 * (abs(motion.x) + abs(motion.y));\n"
			+ "}\n"
			+ "vec2 estimate(sampler2D source, sampler2D target, vec2 origin, float stillCost) {\n"
			+ "    vec2 best = vec2(0.0);\n"
			+ "    float bestCost = stillCost;\n"
			+ "    for (int row = 0; row < 3; row++) {\n"
			+ "        for (int col = 0; col < 3; col++) {\n"
			+ "            vec2 motion = vec2(float(col), float(row)) - 1.0;\n"
			+ "            float cost = blockCost(source, target, origin, motion) + penalty(motion);\n"
			+ "            if (cost < bestCost) {\n"
			+ "                bestCost = cost;\n"
			+ "                best = motion;\n"
			+ "            }\n"
			+ "        }\n"
			+ "    }\n"
			+ "    if (bestCost <= penalty(best)) return best;\n"
			+ "    vec2 center = vec2(0.0);\n"
			+ "    float coarseBest = 1.0;\n"
			+ "    for (int row = 0; row < 17; row++) {\n"
			+ "        for (int col = 0; col < 17; col++) {\n"
			+ "            vec2 motion = (vec2(float(col), float(row)) - 8.0) * 2.0;\n"
			+ "            float cost = coarseCost(source, target, origin, motion) + penalty(motion);\n"
			+ "            if (cost < coarseBest) {\n"
			+ "                coarseBest = cost;\n"
			+ "                center = motion;\n"
			+ "            }\n"
			+ "        }\n"
			+ "    }\n"
			+ "    for (int row = 0; row < 3; row++) {\n"
			+ "        for (int col = 0; col < 3; col++) {\n"
			+ "            vec2 motion = center + vec2(float(col), float(row)) - 1.0;\n"
			+ "            if (any(greaterThan(abs(motion), vec2(16.0)))) continue;\n"
			+ "            float cost = blockCost(source, target, origin, motion) + penalty(motion);\n"
			+ "            if (cost < bestCost) {\n"
			+ "                bestCost = cost;\n"
			+ "                best = motion;\n"
			+ "            }\n"
			+ "        }\n"
			+ "    }\n"
			+ "    return best;\n"
			+ "}\n"
			+ "void main() {\n"
			+ "    vec2 origin = floor(gl_FragCoord.xy) * uBlock;\n"
			+ "    float stillCost = blockCost(uPrev, uCurr, origin, vec2(0.0));\n"
			+ "    vec4 field = vec4(0.0);\n"
			+ "    if (stillCost > 0.0) {\n"
			+ "        field.xy = estimate(uPrev, uCurr, origin, stillCost);\n"
			+ "        field.zw = estimate(uCurr, uPrev, origin, stillCost);\n"
			+ "    }\n"
			+ "    gl_FragColor = (field + 127.0) / 255.0;\n"
			+ "}\n";

	private static final String FRAGMENT_WARP = HEADER
			+ "uniform sampler2D uField;\n"
			+ "uniform vec2 uFieldSize;\n"
			+ "uniform float uT;\n"
			+ "uniform float uSnap;\n"
			+ "vec4 fieldAt(vec2 block) {\n"
			+ "    vec4 encoded = texture2D(uField, (block + 0.5) / uFieldSize);\n"
			+ "    return floor(encoded * 255.0 + 0.5) - 127.0;\n"
			+ "}\n"
			+ "float residual(vec2 previous, vec2 current) {\n"
			+ "    return difference(fetch(uPrev, previous), fetch(uCurr, current));\n"
			+ "}\n"
			+ "float crossError(vec2 previous, vec2 current) {\n"
			+ "    vec2 horizontal = vec2(1.0, 0.0);\n"
			+ "    vec2 vertical = vec2(0.0, 1.0);\n"
			+ "    return residual(previous - horizontal, current - horizontal)\n"
			+ "         + residual(previous + horizontal, current + horizontal)\n"
			+ "         + residual(previous - vertical, current - vertical)\n"
			+ "         + residual(previous + vertical, current + vertical);\n"
			+ "}\n"
			+ "vec2 shift(vec2 motion) {\n"
			+ "    return sign(motion) * floor(abs(motion) * uT + 0.5);\n"
			+ "}\n"
			+ "bool tracked(vec2 previous, vec2 current) {\n"
			+ "    if (!inside(previous) || !inside(current)) return false;\n"
			+ "    vec2 motion = current - previous;\n"
			+ "    if (any(notEqual(fieldAt(floor(previous / uBlock)).xy, motion))) return false;\n"
			+ "    if (any(notEqual(fieldAt(floor(current / uBlock)).zw, -motion))) return false;\n"
			+ "    return residual(previous, current) <= 0.04 && crossError(previous, current) <= 0.32;\n"
			+ "}\n"
			+ "void consider(vec2 pixel, vec2 motion, bool unchanged, inout vec2 best, inout float score) {\n"
			+ "    if (all(equal(motion, vec2(0.0))) || all(equal(motion, best))) return;\n"
			+ "    vec2 previous = pixel - shift(motion);\n"
			+ "    vec2 current = previous + motion;\n"
			+ "    if (!inside(previous) || !inside(current)) return;\n"
			+ "    vec2 forward = fieldAt(floor(previous / uBlock)).xy;\n"
			+ "    vec2 backward = fieldAt(floor(current / uBlock)).zw;\n"
			+ "    bool fromPrevious = all(equal(forward, motion));\n"
			+ "    bool fromCurrent = all(equal(backward, -motion));\n"
			+ "    if (!fromPrevious && !fromCurrent) return;\n"
			+ "    float center = residual(previous, current);\n"
			+ "    if (center > 0.04) return;\n"
			+ "    bool paired = fromPrevious && fromCurrent;\n"
			+ "    float neighbors = crossError(previous, current);\n"
			+ "    if (neighbors > (paired ? 0.32 : 0.08)) return;\n"
			+ "    if (unchanged) {\n"
			+ "        if (!paired || residual(previous, previous) <= 0.04 || residual(current, current) <= 0.04) return;\n"
			+ "    }\n"
			+ "    float cost = center + neighbors * 0.25 + (paired ? 0.0 : 0.05);\n"
			+ "    if (cost < score) {\n"
			+ "        best = motion;\n"
			+ "        score = cost;\n"
			+ "    }\n"
			+ "}\n"
			+ "void main() {\n"
			+ "    vec2 pixel = floor(gl_FragCoord.xy);\n"
			+ "    vec4 originalPrev = fetch(uPrev, pixel);\n"
			+ "    vec4 originalCurr = fetch(uCurr, pixel);\n"
			+ "    vec4 original = uT < 0.5 ? originalPrev : originalCurr;\n"
			+ "    bool unchanged = difference(originalPrev, originalCurr) <= 0.015;\n"
			+ "    vec2 block = floor(pixel / uBlock);\n"
			+ "    vec4 local = fieldAt(block);\n"
			+ "    vec2 best = vec2(0.0);\n"
			+ "    float score = 1.0;\n"
			+ "    consider(pixel, local.xy, unchanged, best, score);\n"
			+ "    if (score > 0.0) consider(pixel, -local.zw, unchanged, best, score);\n"
			+ "    if (score > 0.0) {\n"
			+ "        for (int row = 0; row < 3; row++) {\n"
			+ "            for (int col = 0; col < 3; col++) {\n"
			+ "                if (row == 1 && col == 1) continue;\n"
			+ "                vec4 nearby = fieldAt(block + vec2(float(col), float(row)) - 1.0);\n"
			+ "                if (score > 0.0 && any(notEqual(nearby.xy, local.xy))) {\n"
			+ "                    consider(pixel, nearby.xy, unchanged, best, score);\n"
			+ "                }\n"
			+ "                if (score > 0.0 && any(notEqual(nearby.zw, local.zw)) && any(notEqual(nearby.xy, -nearby.zw))) {\n"
			+ "                    consider(pixel, -nearby.zw, unchanged, best, score);\n"
			+ "                }\n"
			+ "            }\n"
			+ "        }\n"
			+ "    }\n"
			+ "    if (score < 1.0) {\n"
			+ "        vec2 previous = pixel - shift(best);\n"
			+ "        vec4 first = fetch(uPrev, previous);\n"
			+ "        vec4 second = fetch(uCurr, previous + best);\n"
			+ "        gl_FragColor = uSnap > 0.5 ? (uT < 0.5 ? first : second) : mix(first, second, uT);\n"
			+ "        return;\n"
			+ "    }\n"
			+ "    if (!unchanged) {\n"
			+ "        bool leaving = any(notEqual(shift(local.xy), vec2(0.0))) && tracked(pixel, pixel + local.xy);\n"
			+ "        bool arriving = any(notEqual(shift(-local.zw), -local.zw)) && tracked(pixel + local.zw, pixel);\n"
			+ "        if (leaving != arriving) original = leaving ? originalCurr : originalPrev;\n"
			+ "    }\n"
			+ "    gl_FragColor = original;\n"
			+ "}\n";

	private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4)
			.order(ByteOrder.nativeOrder()).asFloatBuffer();

	private boolean ready;
	private String error = "";

	private int estimateProgram;
	private int warpProgram;
	private int uEstPrev, uEstCurr, uEstSize, uEstBlock;
	private int uWarpPrev, uWarpCurr, uWarpField, uWarpSize, uWarpFieldSize, uWarpBlock, uWarpT, uWarpSnap;

	/** frame textures: [prevIndex] holds the previous game frame, the other one the current. */
	private final int[] frameTex = new int[2];
	private int prevIndex;
	private int fieldTex;
	private int outTex;
	private int fieldFbo;
	private int outFbo;

	private int width;
	private int height;
	private int fieldWidth;
	private int fieldHeight;
	private boolean hasFrames;
	private boolean fieldValid;
	private int blockSize = DEFAULT_BLOCK;

	private final int[] savedProgram = new int[1];
	private final int[] savedFbo = new int[1];
	private final int[] savedViewport = new int[4];
	private final int[] savedActive = new int[1];
	private final int[] savedTexture = new int[1];
	private final int[] ids = new int[2];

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
	boolean setBlockSize(int size) {
		int normalized = size == 4 ? 4 : DEFAULT_BLOCK;
		if (normalized == blockSize) {
			return false;
		}
		blockSize = normalized;
		// the motion field resolution depends on the block size: force reallocation
		width = 0;
		height = 0;
		hasFrames = false;
		fieldValid = false;
		return true;
	}

	/**
	 * Compiles the programs and creates the GL objects.
	 *
	 * @return false if the device cannot run the passes, see {@link #getError()}
	 */
	boolean init() {
		release();
		save();
		try {
			int vertex = compile(GL_VERTEX_SHADER, VERTEX);
			int estimate = compile(GL_FRAGMENT_SHADER, FRAGMENT_ESTIMATE);
			int warp = compile(GL_FRAGMENT_SHADER, FRAGMENT_WARP);
			if (vertex == 0 || estimate == 0 || warp == 0) {
				return fail("shader compile failed");
			}
			estimateProgram = link(vertex, estimate);
			warpProgram = link(vertex, warp);
			glDeleteShader(vertex);
			glDeleteShader(estimate);
			glDeleteShader(warp);
			if (estimateProgram == 0 || warpProgram == 0) {
				return fail("shader link failed");
			}

			uEstPrev = glGetUniformLocation(estimateProgram, "uPrev");
			uEstCurr = glGetUniformLocation(estimateProgram, "uCurr");
			uEstSize = glGetUniformLocation(estimateProgram, "uSize");
			uEstBlock = glGetUniformLocation(estimateProgram, "uBlock");
			uWarpPrev = glGetUniformLocation(warpProgram, "uPrev");
			uWarpCurr = glGetUniformLocation(warpProgram, "uCurr");
			uWarpField = glGetUniformLocation(warpProgram, "uField");
			uWarpSize = glGetUniformLocation(warpProgram, "uSize");
			uWarpFieldSize = glGetUniformLocation(warpProgram, "uFieldSize");
			uWarpBlock = glGetUniformLocation(warpProgram, "uBlock");
			uWarpT = glGetUniformLocation(warpProgram, "uT");
			uWarpSnap = glGetUniformLocation(warpProgram, "uSnap");

			int[] textures = new int[4];
			glGenTextures(4, textures, 0);
			frameTex[0] = textures[0];
			frameTex[1] = textures[1];
			fieldTex = textures[2];
			outTex = textures[3];
			for (int texture : textures) {
				glBindTexture(GL_TEXTURE_2D, texture);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
				glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
			}
			glGenFramebuffers(2, ids, 0);
			fieldFbo = ids[0];
			outFbo = ids[1];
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
	}

	void release() {
		if (ready) {
			glDeleteProgram(estimateProgram);
			glDeleteProgram(warpProgram);
			glDeleteTextures(4, new int[]{frameTex[0], frameTex[1], fieldTex, outTex}, 0);
			glDeleteFramebuffers(2, new int[]{fieldFbo, outFbo}, 0);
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
			if (prev.getWidth() != width || prev.getHeight() != height) {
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
				GLUtils.texImage2D(GL_TEXTURE_2D, 0, prev, 0);
			}
			glBindTexture(GL_TEXTURE_2D, frameTex[1 - prevIndex]);
			GLUtils.texImage2D(GL_TEXTURE_2D, 0, curr, 0);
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

	/**
	 * Renders the frame at position {@code t} (0 = previous, 1 = current game
	 * frame) and copies it into {@code dstTexture}.
	 *
	 * @return false if nothing was written to {@code dstTexture}
	 */
	boolean draw(float t, boolean snap, int dstTexture) {
		if (!ready || !hasFrames) {
			return false;
		}
		save();
		try {
			if (!fieldValid) {
				boolean dither = glIsEnabled(GL_DITHER);
				if (dither) glDisable(GL_DITHER);
				try {
					estimate();
				} finally {
					if (dither) glEnable(GL_DITHER);
				}
				if (glGetError() != GL_NO_ERROR) {
					return false;
				}
				fieldValid = true;
			}
			warp(t, snap);

			glActiveTexture(GL_TEXTURE0);
			glBindTexture(GL_TEXTURE_2D, dstTexture);
			glCopyTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 0, 0, width, height, 0);
			return glGetError() == GL_NO_ERROR;
		} finally {
			restore();
		}
	}

	private void estimate() {
		glBindFramebuffer(GL_FRAMEBUFFER, fieldFbo);
		glViewport(0, 0, fieldWidth, fieldHeight);
		glUseProgram(estimateProgram);
		bindTexture(GL_TEXTURE0, frameTex[prevIndex]);
		bindTexture(GL_TEXTURE1, frameTex[1 - prevIndex]);
		glUniform1i(uEstPrev, 0);
		glUniform1i(uEstCurr, 1);
		glUniform2f(uEstSize, width, height);
		glUniform1f(uEstBlock, blockSize);
		drawQuad();
	}

	private void warp(float t, boolean snap) {
		glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
		glViewport(0, 0, width, height);
		glUseProgram(warpProgram);
		bindTexture(GL_TEXTURE0, frameTex[prevIndex]);
		bindTexture(GL_TEXTURE1, frameTex[1 - prevIndex]);
		bindTexture(GL_TEXTURE2, fieldTex);
		glUniform1i(uWarpPrev, 0);
		glUniform1i(uWarpCurr, 1);
		glUniform1i(uWarpField, 2);
		glUniform2f(uWarpSize, width, height);
		glUniform2f(uWarpFieldSize, fieldWidth, fieldHeight);
		glUniform1f(uWarpBlock, blockSize);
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
		fieldWidth = (w + blockSize - 1) / blockSize;
		fieldHeight = (h + blockSize - 1) / blockSize;
		hasFrames = false;

		glActiveTexture(GL_TEXTURE0);
		glBindTexture(GL_TEXTURE_2D, fieldTex);
		glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, fieldWidth, fieldHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
		glBindTexture(GL_TEXTURE_2D, outTex);
		glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);

		glBindFramebuffer(GL_FRAMEBUFFER, fieldFbo);
		glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, fieldTex, 0);
		boolean complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
		glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
		glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, outTex, 0);
		complete &= glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
		if (!complete || glGetError() != GL_NO_ERROR) {
			fail("framebuffer is not complete");
			ready = false;
			return false;
		}
		Log.i(TAG, "frame size " + w + "x" + h + ", motion field " + fieldWidth + "x" + fieldHeight);
		return true;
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
