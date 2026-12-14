package javax.microedition.lcdui.graphics;

import android.graphics.Rect;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class RegionMotion {
	private static final int RADIUS = 16;
	private static final int MAX_REGIONS = 32;
	private static final int SAMPLE_COUNT = 64;
	private static final int MIN_CHANGED_PIXELS = 8;
	private static final float SCENE_CUT_THRESHOLD = 24f;
	private static final int PREVIOUS = 1;
	private static final int CURRENT = 2;
	private final Rect[] regions = new Rect[MAX_REGIONS];
	private final Rect bounds = new Rect();
	private final int[] samples = new int[SAMPLE_COUNT * 2];
	private final int[] sampleColumns = new int[SAMPLE_COUNT * 2];
	private final int[] sampleRows = new int[SAMPLE_COUNT * 2];
	private final int[] shiftOffsets = new int[(RADIUS + 1) * (RADIUS + 1)];
	private final int width;
	private final int height;
	private final byte[] coverage;
	private final ByteBuffer field;
	private int count;
	private int motionX;
	private int motionY;
	private int changedPixels;
	private long diffSum;
	private int diffSamples;

	static final class Estimate {
		boolean eligible;
		ByteBuffer field;
		int changedPixels;
		int acceptedRegions;
		float meanDiff;
	}

	RegionMotion(int width, int height) {
		this.width = width;
		this.height = height;
		coverage = new byte[width * height];
		field = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.BIG_ENDIAN);
		for (int index = 0; index < regions.length; index++) {
			regions[index] = new Rect();
		}
	}

	Estimate estimate(int[] previous, int[] current, int blockSize, int scale) {
		Estimate result = new Estimate();
		boolean collected = collectRegions(previous, current, blockSize);
		result.changedPixels = changedPixels;
		result.meanDiff = diffSamples == 0 ? 0f : (float) diffSum / diffSamples;
		result.eligible = collected && changedPixels >= MIN_CHANGED_PIXELS
				&& result.meanDiff <= SCENE_CUT_THRESHOLD;
		if (!result.eligible) {
			return result;
		}
		Arrays.fill(coverage, (byte) 0);
		boolean accepted = false;
		for (int index = 0; index < count; index++) {
			Rect region = regions[index];
			if (!findMotion(region, previous, current, blockSize)) {
				continue;
			}
			boolean scroll = count == 1 && region.width() >= width - RADIUS
					&& region.height() >= height - RADIUS && matchesScroll(previous, current);
			if (scroll || traceSprite(region, previous, current, scale)) {
				if (!accepted) {
					field.clear();
					for (int pixel = 0; pixel < coverage.length; pixel++) field.putInt(0);
					field.rewind();
					accepted = true;
				}
				if (scroll) region.set(0, 0, width, height);
				writeRegion(region, scroll);
				result.acceptedRegions++;
			}
		}
		result.field = accepted ? field : null;
		return result;
	}

	private boolean collectRegions(int[] previous, int[] current, int blockSize) {
		count = 0;
		changedPixels = 0;
		diffSum = 0;
		diffSamples = 0;
		for (int top = 0; top < height; top += blockSize) {
			int bottom = Math.min(top + blockSize, height);
			for (int left = 0; left < width; left += blockSize) {
				int right = Math.min(left + blockSize, width);
				bounds.setEmpty();
				for (int row = top; row < bottom; row++) {
					for (int col = left; col < right; col++) {
						int pixel = row * width + col;
						if ((pixel & 3) == 0) diffSamples += 3;
						if (previous[pixel] != current[pixel]) {
							changedPixels++;
							if ((pixel & 3) == 0) {
								int p = previous[pixel];
								int q = current[pixel];
								diffSum += Math.abs(((p >> 16) & 0xff) - ((q >> 16) & 0xff))
										+ Math.abs(((p >> 8) & 0xff) - ((q >> 8) & 0xff))
										+ Math.abs((p & 0xff) - (q & 0xff));
							}
							bounds.union(col, row, col + 1, row + 1);
						}
					}
				}
				if (bounds.isEmpty()) continue;
				for (int index = 0; index < count; ) {
					Rect other = regions[index];
					if (other.intersects(bounds.left - RADIUS, bounds.top - RADIUS,
							bounds.right + RADIUS, bounds.bottom + RADIUS)) {
						bounds.union(other);
						other.set(regions[--count]);
						index = 0;
					} else {
						index++;
					}
				}
				if (count == regions.length) return false;
				regions[count++].set(bounds);
			}
		}
		return true;
	}

	private boolean findMotion(Rect region, int[] previous, int[] current, int blockSize) {
		int changes = 0;
		for (int row = region.top; row < region.bottom; row++) {
			for (int col = region.left; col < region.right; col++) {
				int pixel = row * width + col;
				if (previous[pixel] != current[pixel]) changes++;
			}
		}
		if (changes < 8) return false;
		int size = Math.min(changes, blockSize == 4 ? samples.length : SAMPLE_COUNT);
		int sample = 0;
		int accumulator = changes / 2;
		for (int row = region.top; row < region.bottom; row++) {
			for (int col = region.left; col < region.right; col++) {
				int pixel = row * width + col;
				if (previous[pixel] == current[pixel]) continue;
				accumulator += size;
				if (accumulator >= changes) {
					samples[sample] = pixel;
					sampleColumns[sample] = col;
					sampleRows[sample] = row;
					sample++;
					accumulator -= changes;
				}
			}
		}
		int rangeX = Math.min(RADIUS, region.width() - 1);
		int rangeY = Math.min(RADIUS, region.height() - 1);
		if (blockSize != 4 && (rangeX > 1 || rangeY > 1)) {
			if (searchMotion(region, previous, current, size,
					-rangeX, -rangeY, rangeX, rangeY, 2)) {
				int coarseX = motionX;
				int coarseY = motionY;
				if (searchMotion(region, previous, current, size,
						Math.max(-rangeX, coarseX - 1), Math.max(-rangeY, coarseY - 1),
						Math.min(rangeX, coarseX + 1), Math.min(rangeY, coarseY + 1), 1)) {
					return true;
				}
			}
		}
		return searchMotion(region, previous, current, size,
				-rangeX, -rangeY, rangeX, rangeY, 1);
	}

	private boolean searchMotion(Rect region, int[] previous, int[] current, int size,
			int left, int top, int right, int bottom, int step) {
		int best = 0;
		int second = 0;
		int bestX = 0;
		int bestY = 0;
		for (int vertical = top; vertical <= bottom; vertical += step) {
			for (int horizontal = left; horizontal <= right; horizontal += step) {
				if (horizontal == 0 && vertical == 0) continue;
				int offset = vertical * width + horizontal;
				int score = 0;
				for (int index = 0; index < size; index++) {
					int pixel = samples[index];
					int col = sampleColumns[index];
					int row = sampleRows[index];
					if (region.contains(col + horizontal, row + vertical)) {
						score += support(previous, current, pixel, pixel + offset);
					}
					if (region.contains(col - horizontal, row - vertical)) {
						score += support(previous, current, pixel - offset, pixel);
					}
				}
				if (score > best) {
					second = best;
					best = score;
					bestX = horizontal;
					bestY = vertical;
				} else {
					second = Math.max(second, score);
				}
			}
		}
		motionX = bestX;
		motionY = bestY;
		return best >= size * 3 && best - second >= Math.max(1, best / 40);
	}

	private int support(int[] previous, int[] current, int start, int end) {
		if (previous[start] != current[end]) return 0;
		int score = 1;
		if (start % width > 0 && end % width > 0 && previous[start - 1] == current[end - 1]) score++;
		if (start % width + 1 < width && end % width + 1 < width && previous[start + 1] == current[end + 1]) score++;
		if (start >= width && end >= width && previous[start - width] == current[end - width]) score++;
		if (start + width < previous.length && end + width < current.length
				&& previous[start + width] == current[end + width]) score++;
		return score;
	}

	private boolean matchesScroll(int[] previous, int[] current) {
		if (Math.abs(motionX) * 2 >= width || Math.abs(motionY) * 2 >= height) return false;
		int offset = motionY * width + motionX;
		for (int row = Math.max(0, -motionY); row < height - Math.max(0, motionY); row++) {
			for (int col = Math.max(0, -motionX); col < width - Math.max(0, motionX); col++) {
				int pixel = row * width + col;
				if (previous[pixel] != current[pixel + offset]) return false;
			}
		}
		return true;
	}

	private boolean traceSprite(Rect region, int[] previous, int[] current, int scale) {
		int offset = motionY * width + motionX;
		for (int row = region.top; row < region.bottom; row++) {
			for (int col = region.left; col < region.right; col++) {
				int start = row * width + col;
				if (previous[start] == current[start]) continue;
				int end = start;
				int nextCol = col + motionX;
				int nextRow = row + motionY;
				while (region.contains(nextCol, nextRow) && previous[end] == current[end + offset]) {
					end += offset;
					if (previous[end] != current[end]) {
						for (int pixel = start; pixel != end; pixel += offset) {
							coverage[pixel] |= PREVIOUS;
							coverage[pixel + offset] |= CURRENT;
						}
						break;
					}
					nextCol += motionX;
					nextRow += motionY;
				}
			}
		}
		int steps = intermediateShifts(scale);
		for (int row = region.top; row < region.bottom; row++) {
			for (int col = region.left; col < region.right; col++) {
				int pixel = row * width + col;
				if (previous[pixel] != current[pixel] && coverage[pixel] == 0) return false;
				if (coverage[pixel] == (PREVIOUS | CURRENT)) {
					for (int step = 0; step < steps; step++) {
						if ((coverage[pixel - shiftOffsets[step]] & PREVIOUS) == 0) return false;
					}
				}
			}
		}
		return true;
	}

	private int intermediateShifts(int scale) {
		int horizontal = Math.abs(motionX);
		int vertical = Math.abs(motionY);
		int steps = 0;
		int reach = 2 * scale - 1;
		for (int movedY = 0; movedY <= vertical; movedY++) {
			int centerY = 2 * scale * movedY;
			for (int movedX = 0; movedX <= horizontal; movedX++) {
				if (movedX == 0 && movedY == 0) continue;
				if (movedX == horizontal && movedY == vertical) continue;
				int centerX = 2 * scale * movedX;
				if ((centerX - reach) * vertical >= (centerY + reach) * horizontal
						|| (centerY - reach) * horizontal >= (centerX + reach) * vertical) continue;
				shiftOffsets[steps++] = movedX * Integer.signum(motionX) + movedY * Integer.signum(motionY) * width;
			}
		}
		return steps;
	}

	private void writeRegion(Rect region, boolean scroll) {
		int encoded = ((motionX + 128) << 24) | ((motionY + 128) << 16);
		for (int row = region.top; row < region.bottom; row++) {
			for (int col = region.left; col < region.right; col++) {
				int pixel = row * width + col;
				field.putInt(pixel * 4, encoded | (scroll ? 4 : coverage[pixel]));
			}
		}
	}
}
