package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import de.kiliantaubmann.bella.core.util.CancelToken;

/**
 * Extensions of an object, bounded and only from what SAP advertises:
 * appends of a table or structure through the enhancement relation its
 * metadata links (also appends with only value helps or foreign keys), and
 * behavior extensions of a behavior definition from its where-used list,
 * each verified by an {@code extend behavior for} statement on an entity the
 * base defines. Follows ARC-1's extension discovery
 * ({@code src/adt/ddic-extensions.ts}, {@code src/adt/bdef-extensions.ts},
 * MIT), verified there on 7.50, 7.58 and BTP for appends and on 7.58 and BTP
 * for behavior extensions. Class enhancements and source plug-ins are not
 * read: their services differ per release and can dump on 7.58.
 */
final class AdtExtensions {

	private static final String REL = "http://www.sap.com/adt/relations/enhancements";
	static final String ELEMENTS = "application/vnd.sap.adt.elementinfo+xml";
	private static final Pattern NAME = Pattern.compile("(?i)(?:/[a-z0-9_]+/)?[a-z0-9_$]{1,30}");
	/** Behavior extensions verified at most per call. */
	static final int MAX_BDEF_CANDIDATES = 20;

	private AdtExtensions() {
	}

	private static String path(String href) {
		return java.net.URLDecoder.decode(href.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8)
				.toUpperCase(Locale.ROOT);
	}

	/** Appends of a table or structure; {@code base} is its object URI. */
	static String ddic(AdtClient c, AdtObjectRef ref, CancelToken cancel) throws IOException {
		String base = AdtObjectRef.objectUri(ref.uri());
		String name = ref.name().toUpperCase(Locale.ROOT);
		AdtResponse meta = c.exchange(AdtRequest.get(base + "?version=active", "application/*"), cancel);
		if (meta.status() == 404) {
			throw new AdtException(404, "No active " + name + " (TABL).");
		}
		if (!meta.ok()) {
			throw new AdtException(meta.status(), AdtErrors.message(meta));
		}
		Document d = AdtXml.parse(meta.body());
		Element root = d.getDocumentElement();
		if (root == null || !AdtXml.attr(root, "name").equalsIgnoreCase(name)) {
			throw new AdtException(502, "SAP's metadata of " + name + " names another object; no extensions read.");
		}
		List<String> hrefs = new ArrayList<>();
		for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element e && "link".equals(e.getLocalName()) && REL.equals(AdtXml.attr(e, "rel"))) {
				hrefs.add(AdtXml.attr(e, "href"));
			}
		}
		if (hrefs.isEmpty()) {
			return name + ": SAP advertises no enhancement relation for it, so its appends cannot be read this way "
					+ "(adt_navigate 'structure' searches for append structures).";
		}
		if (hrefs.size() > 1) {
			throw new AdtException(502, "SAP advertises two enhancement relations for " + name + "; no extensions read.");
		}
		String href = hrefs.get(0);
		String link = href.startsWith("./") ? base.substring(0, base.lastIndexOf('/') + 1) + href.substring(2) : href;
		// only the two observed paths below the owner itself
		if (!List.of(path(base + "/enhancements"), path(base + "/enhancement/elements")).contains(path(link))
				|| link.contains("?") || link.contains("#")) {
			throw new AdtException(502, "SAP's enhancement relation of " + name + " points elsewhere (" + href
					+ "); no extensions read.");
		}
		AdtResponse r = c.exchange(AdtRequest.get(link, ELEMENTS), cancel);
		if (List.of(404, 405, 406, 415, 501).contains(r.status())) {
			return name + ": this system offers no enhancement service for it (HTTP " + r.status() + ").";
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		Element info = AdtXml.parse(r.body()).getDocumentElement();
		if (info == null || !"elementInfo".equals(info.getLocalName())
				|| !AdtXml.attr(info, "name").isEmpty() && !AdtXml.attr(info, "name").equalsIgnoreCase(name)) {
			throw new AdtException(502, "SAP's enhancement answer is not about " + name + "; no extensions read.");
		}
		List<String> appends = new ArrayList<>();
		for (Node n = info.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (!(n instanceof Element e) || !"elementInfo".equals(e.getLocalName())) {
				continue;
			}
			String child = AdtXml.attr(e, "name");
			if (!NAME.matcher(child).matches() || !"TABL/DS".equals(AdtXml.attr(e, "type"))) {
				throw new AdtException(502, "SAP's enhancement answer of " + name + " holds an invalid append; no "
						+ "extensions read.");
			}
			String sw = AdtXml.attr(e, "switch");
			appends.add(child.toUpperCase(Locale.ROOT) + (sw.isEmpty() ? "" : " (switch " + sw + ")"));
		}
		if (appends.isEmpty()) {
			return name + ": SAP lists no append.";
		}
		return name + ": " + appends.size() + " direct append" + (appends.size() == 1 ? "" : "s")
				+ " (whether a switch makes them active is not checked; read one with adt_read_source type TABL):\n- "
				+ String.join("\n- ", appends) + "\n";
	}

	/**
	 * Entity names of top-level {@code define behavior for} or
	 * {@code extend behavior for} statements; comments and literals do not count.
	 */
	static Set<String> entities(String source, String kind) {
		StringBuilder clean = new StringBuilder();
		int depth = 0;
		for (int i = 0; i < source.length(); i++) {
			char ch = source.charAt(i);
			if (source.startsWith("//", i) || ch == '*' && (i == 0 || source.charAt(i - 1) == '\n')) {
				while (i < source.length() && source.charAt(i) != '\n') {
					i++;
				}
				clean.append('\n');
				continue;
			}
			if (source.startsWith("/*", i)) {
				int end = source.indexOf("*/", i + 2);
				i = end < 0 ? source.length() : end + 1;
				clean.append(' ');
				continue;
			}
			if (ch == '\'' || ch == '"' || ch == '`' || ch == '|') {
				int j = i + 1;
				while (j < source.length() && source.charAt(j) != ch) {
					j += source.charAt(j) == '\\' ? 2 : 1;
				}
				i = j;
				clean.append(" '' ");
				continue;
			}
			if (ch == '{') {
				depth++;
				clean.append(depth == 1 ? " { " : ' ');
				continue;
			}
			if (ch == '}') {
				depth = Math.max(0, depth - 1);
				clean.append(depth == 0 ? " } " : ' ');
				continue;
			}
			clean.append(depth == 0 ? ch : ' ');
		}
		Set<String> out = new LinkedHashSet<>();
		Matcher m = Pattern.compile("(?i)(?:^|[;}\\s])" + kind + "\\s+behavior\\s+for\\s+([A-Za-z0-9_/]+)")
				.matcher(clean);
		while (m.find()) {
			out.add(m.group(1).toUpperCase(Locale.ROOT));
		}
		return out;
	}

	/** Behavior definitions that extend the entities of {@code ref}. */
	static String bdef(AdtClient c, AdtObjectRef ref, Predicate<AdtObjectRef> allowed, CancelToken cancel)
			throws IOException {
		String base = AdtObjectRef.objectUri(ref.uri());
		String name = ref.name().toUpperCase(Locale.ROOT);
		Set<String> defined = entities(c.readSource(base, null, "active", cancel), "define");
		if (defined.isEmpty()) {
			return name + ": its active source defines no behavior, so no extension can be checked.";
		}
		List<AdtObjectRef> candidates = c.whereUsed(base, cancel).stream()
				.filter(u -> u.type().toUpperCase(Locale.ROOT).startsWith("BDEF") && !u.name().equalsIgnoreCase(name))
				.toList();
		List<String> found = new ArrayList<>();
		List<String> issues = new ArrayList<>();
		List<String> hidden = new ArrayList<>();
		int checked = 0;
		for (AdtObjectRef cand : candidates) {
			if (!allowed.test(cand)) {
				hidden.add(cand.name());
				continue;
			}
			if (checked++ >= MAX_BDEF_CANDIDATES) {
				issues.add((candidates.size() - MAX_BDEF_CANDIDATES) + " more candidates not checked");
				break;
			}
			try {
				String src = c.readSource(AdtObjectRef.uriFor(cand.name(), "BDEF"), null, "active", cancel);
				Set<String> extended = entities(src, "extend");
				extended.retainAll(defined);
				if (!extended.isEmpty()) {
					found.add(cand.name().toUpperCase(Locale.ROOT) + " extends " + String.join(", ", extended));
				}
			} catch (AdtException e) {
				issues.add(cand.name() + " could not be read (HTTP " + e.status() + ")");
			}
		}
		StringBuilder sb = new StringBuilder(name).append(": ");
		sb.append(found.isEmpty() ? "no behavior extension found" : found.size() + " behavior extension"
				+ (found.size() == 1 ? "" : "s") + ":\n- " + String.join("\n- ", found)).append('\n');
		if (!issues.isEmpty()) {
			sb.append("Incomplete: ").append(String.join("; ", issues)).append(".\n");
		}
		if (!hidden.isEmpty()) {
			sb.append("Left out (outside the development package): ").append(String.join(", ", hidden)).append(".\n");
		}
		return sb.append("Found through the where-used index, which SAP may not have filled completely; whether an "
				+ "extension is active at runtime is not checked.").toString();
	}
}
