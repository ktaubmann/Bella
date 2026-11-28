package de.kiliantaubmann.bella.core.abap;

import java.util.List;
import java.util.Optional;

/** Text edits that keep ABAP formatting intact. */
public final class AbapEdit {

	/** Replace {@code length} characters at {@code offset} with {@code text}. */
	public record Replacement(int offset, int length, String text) {

		public String applyTo(String source) {
			return source.substring(0, offset) + text + source.substring(offset + length);
		}
	}

	private AbapEdit() {
	}

	/** An exact text replacement that does not match exactly once. */
	public static final class NoUniqueMatch extends Exception {
		private static final long serialVersionUID = 1L;

		NoUniqueMatch(String message) {
			super(message);
		}
	}

	/**
	 * The source with the one exact occurrence of {@code oldText} replaced by
	 * {@code newText} (empty deletes it), as ARC-1's {@code edit_content}.
	 * Line breaks of both texts follow the source (CRLF or LF); everything
	 * outside the match stays byte for byte.
	 *
	 * @throws NoUniqueMatch if {@code oldText} is empty, missing or occurs more
	 *                       than once
	 */
	public static String replaceOnce(String source, String oldText, String newText) throws NoUniqueMatch {
		if (oldText == null || oldText.isEmpty()) {
			throw new NoUniqueMatch("Give 'old_text', the exact text to replace.");
		}
		String eol = source.contains("\r\n") ? "\r\n" : "\n";
		String old = oldText.replace("\r\n", "\n").replace("\n", eol);
		String replacement = (newText == null ? "" : newText).replace("\r\n", "\n").replace("\n", eol);
		int at = source.indexOf(old);
		if (at < 0) {
			throw new NoUniqueMatch("'old_text' does not occur in the current source; read it again and copy the text "
					+ "exactly, with its indentation.");
		}
		int count = 0;
		for (int i = at; i >= 0 && count < 3; i = source.indexOf(old, i + 1)) {
			count++;
		}
		if (count > 1) {
			throw new NoUniqueMatch("'old_text' occurs " + (count > 2 ? "more than twice" : "twice")
					+ " in the source; add surrounding lines until it occurs only once.");
		}
		return source.substring(0, at) + replacement + source.substring(at + old.length());
	}

	/**
	 * Replacement for the body of a routine: everything between the opening
	 * statement and the line of the closing statement. The new body is indented
	 * two spaces deeper than the {@code METHOD} line, like the ADT formatter.
	 */
	public static Replacement replaceBody(String src, AbapStructureScanner.Block block, String newBody) {
		String indent = indentationOfLine(src, block.start());
		int from = block.headerEnd();
		int footerLine = lineStart(src, block.footerStart());
		boolean footerOnOwnLine = src.substring(footerLine, block.footerStart()).isBlank() && footerLine > from;
		int to = footerOnOwnLine ? footerLine : block.footerStart();
		String body = indent(stripBlankEdges(newBody), indent + "  ");
		String text = "\n" + (body.isEmpty() ? "" : body + "\n") + (footerOnOwnLine ? "" : indent);
		return new Replacement(from, to - from, text);
	}

	/**
	 * The source with the body of one method replaced, or empty if the method
	 * is not implemented in it. {@code newBody} may still carry its
	 * {@code METHOD …} and {@code ENDMETHOD.} lines; they are dropped.
	 */
	public static Optional<String> replaceMethod(String src, String methodName, String newBody) {
		Optional<AbapStructureScanner.Block> block = AbapSlices.methodBlock(src, methodName);
		if (block.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(replaceBody(src, block.get(), stripMethodFrame(newBody)).applyTo(src));
	}

	/** Drops a leading {@code METHOD x.} and a trailing {@code ENDMETHOD.} statement. */
	static String stripMethodFrame(String body) {
		String b = body.replace("\r\n", "\n").strip();
		List<AbapStructureScanner.Block> blocks = AbapStructureScanner.blocks(b);
		if (blocks.size() >= 1 && blocks.get(0).kind() == AbapStructureScanner.Kind.METHOD && blocks.get(0).start() == 0
				&& b.substring(blocks.get(0).end()).isBlank()) {
			return blocks.get(0).body(b);
		}
		return body;
	}

	/** Re-indents a snippet so that its least indented line starts with {@code indent}. */
	public static String indent(String code, String indent) {
		String[] lines = code.replace("\r\n", "\n").split("\n", -1);
		int min = Integer.MAX_VALUE;
		for (String l : lines) {
			if (l.isBlank()) {
				continue;
			}
			int ws = 0;
			while (ws < l.length() && l.charAt(ws) == ' ') {
				ws++;
			}
			min = Math.min(min, ws);
		}
		if (min == Integer.MAX_VALUE) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < lines.length; i++) {
			String l = lines[i];
			if (i > 0) {
				sb.append('\n');
			}
			if (l.isBlank()) {
				continue;
			}
			// full-line comments must keep the asterisk in column one
			if (l.startsWith("*")) {
				sb.append(l);
			} else {
				sb.append(indent).append(l.substring(Math.min(min, l.length())));
			}
		}
		return sb.toString();
	}

	/** Indentation (spaces and tabs) of the line containing {@code offset}. */
	public static String indentationOfLine(String src, int offset) {
		int ls = lineStart(src, offset);
		int i = ls;
		while (i < src.length() && (src.charAt(i) == ' ' || src.charAt(i) == '\t')) {
			i++;
		}
		return src.substring(ls, i);
	}

	/**
	 * A selection over several lines widened to whole lines where it starts
	 * or ends inside code: selecting from column 1 loses the {@code *} of a
	 * comment line, ending before the last statement of a line cuts it.
	 * One-line selections stay as they are (a part of a statement can be
	 * meant).
	 *
	 * @return offset and length
	 */
	public static int[] wholeLines(String src, int offset, int length) {
		int end = offset + length;
		String selected = src.substring(offset, end);
		if (selected.strip().indexOf('\n') < 0) {
			return new int[] { offset, length };
		}
		int start = offset;
		int ls = lineStart(src, offset);
		if (!src.substring(ls, offset).isBlank()) {
			start = ls;
		}
		int nl = src.indexOf('\n', end);
		int le = nl < 0 ? src.length() : nl;
		if (le > 0 && src.charAt(le - 1) == '\r') {
			le--;
		}
		// a selection that ends at the start of a line ends after the line before it
		if (end > lineStart(src, end) && end < le && !src.substring(end, le).isBlank()) {
			end = le;
		}
		return new int[] { start, end - start };
	}

	public static int lineStart(String src, int offset) {
		int nl = src.lastIndexOf('\n', Math.max(0, offset - 1));
		return nl < 0 ? 0 : nl + 1;
	}

	private static String stripBlankEdges(String s) {
		String[] lines = s.replace("\r\n", "\n").split("\n", -1);
		int a = 0;
		int b = lines.length;
		while (a < b && lines[a].isBlank()) {
			a++;
		}
		while (b > a && lines[b - 1].isBlank()) {
			b--;
		}
		return String.join("\n", java.util.Arrays.asList(lines).subList(a, b));
	}

	/** Characters before the cursor that identify the insertion point again. */
	static final int CURSOR_CONTEXT = 120;

	/**
	 * Where a range of {@code then} is in {@code now}, for editor actions whose
	 * result arrives after the developer may have kept typing: the same place
	 * if the source is unchanged, else the same text found again (the
	 * occurrence closest to the old place). For an empty range (cursor) the
	 * code before it is searched.
	 *
	 * @return offset and length in {@code now}; empty if the text is gone
	 */
	public static Optional<int[]> relocate(String now, String then, int offset, int length) {
		if (now.equals(then)) {
			return Optional.of(new int[] { offset, length });
		}
		if (length == 0) {
			if (offset == 0) {
				return Optional.of(new int[] { 0, 0 });
			}
			String before = then.substring(Math.max(0, offset - CURSOR_CONTEXT), offset);
			return closest(now, before, offset - before.length()).map(at -> new int[] { at + before.length(), 0 });
		}
		String text = then.substring(offset, offset + length);
		return closest(now, text, offset).map(at -> new int[] { at, length });
	}

	private static Optional<Integer> closest(String haystack, String needle, int near) {
		int best = -1;
		for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + 1)) {
			if (best < 0 || Math.abs(at - near) < Math.abs(best - near)) {
				best = at;
			}
		}
		return best < 0 ? Optional.empty() : Optional.of(best);
	}
}
