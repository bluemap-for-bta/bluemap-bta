package bluemapbta.exporter.export;

/** How numbers and colours are written into the pack's JSON. */
final class ValueFormat {

	private ValueFormat() {}

	/** {@code #rrggbb} of the low 24 bits. */
	static String hex(int rgb) {
		String digits = Integer.toHexString(rgb & 0xFFFFFF);
		return "#" + "000000".substring(digits.length()) + digits;
	}

	/** Rounded to 1/1000: model coordinates of blocks. */
	static double round3(double d) {
		return Math.round(d * 1000) / 1000.0;
	}

	/** Rounded to 1/10000: tile entity models and font metrics. */
	static double round4(double d) {
		return Math.round(d * 10000) / 10000.0;
	}

}
