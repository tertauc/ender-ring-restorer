package dev.enderring.restorer;

/**
 * The ring geometry shared by every injection point.
 *
 * <p>The original code divided the block coordinates by 8 to get section coordinates and then
 * evaluated {@code x * x + z * z} in 32-bit {@code int} arithmetic. Once the sum passes
 * {@code 2^31 - 1} it wraps negative, which is what turned the main island density into
 * {@code NaN} and carved the void rings. Every {@code 2^32} of squared distance the sign flips
 * again, so the rings repeat, narrowing as the radius grows.
 */
public final class EndRing {
	private EndRing() {
	}

	public static boolean isVoid(int blockX, int blockZ) {
		int sectionX = blockX / 8;
		int sectionZ = blockZ / 8;
		return sectionX * sectionX + sectionZ * sectionZ < 0;
	}
}
