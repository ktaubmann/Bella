package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import de.kiliantaubmann.bella.core.util.CancelToken;

/**
 * SAP's RAP service generators (ADT's "Generate ABAP Repository Objects"):
 * one database table becomes an OData UI or Web API service with CDS views,
 * behavior definition and pool, service definition and binding. Every
 * endpoint comes from the generator feed; the run is sent once and every
 * planned object is read back. Contract follows ARC-1
 * ({@code src/adt/service-generator.ts}, {@code src/handlers/write/generate.ts},
 * MIT), verified there on SAP_BASIS 7.58, 8.16 and BTP; 7.50 has no
 * generators. In Bella it was tested against a simulated backend only.
 */
final class AdtServiceGenerator {

	/** Bella's names for the generators and the ids SAP's feed uses for them (8.16, 7.58). */
	static final Map<String, List<String>> GENERATORS = Map.of("ui", List.of("ui-service", "uiservice"), "webapi",
			List.of("webapi-service", "webapiservice"));

	// only <prefix><id> (run) and <prefix><id>/<rel> are ever called
	private static final List<String> PREFIXES = List.of("/sap/bc/adt/rap/generators/ui/",
			"/sap/bc/adt/businessservices/generators/");
	private static final String REL = "http://www.sap.com/adt/repository/generator";
	private static final String CHECKS = "package,referencedobject,authorization";
	private static final String FEED = "application/atom+xml;type=feed";

	private AdtServiceGenerator() {
	}

	private record Endpoint(String path, String mediaType) {
	}

	private record Generator(String id, Endpoint content, Endpoint validation, Endpoint preview, Endpoint run) {
	}

	record Planned(String type, String name, String uri, String operation) {
	}

	/** The table as ADT names it in {@code referencedObject}: lower case. */
	static String tableUri(String table) {
		return "/sap/bc/adt/ddic/tables/" + AdtObjectRef.encodeName(table);
	}

	private static String query(String path, String... keyValues) {
		StringBuilder sb = new StringBuilder(path);
		for (int i = 0; i + 1 < keyValues.length; i += 2) {
			if (keyValues[i + 1] != null) {
				sb.append(sb.indexOf("?") < 0 ? '?' : '&').append(keyValues[i]).append('=')
						.append(AdtClient.enc(keyValues[i + 1]).replace("+", "%20"));
			}
		}
		return sb.toString();
	}

	private static String hostPath(String href) {
		String h = href == null ? "" : href.trim().replaceFirst("\\?.*", "");
		h = h.replaceFirst("^adt://[^/]+", "").replaceFirst("^https?://[^/]+", "");
		return h.startsWith("/") ? h : "";
	}

	/** The generator from the feed; {@code null} when SAP offers none with this name. */
	private static Generator find(AdtClient c, String name, String table, List<String> offered, CancelToken cancel)
			throws IOException {
		String feed = AdtDiagnostics.getOrNull(c, query("/sap/bc/adt/repository/generators", "referencedObject",
				tableUri(table)), FEED, cancel);
		if (feed == null) {
			throw new AdtException(404, "This system has no ADT object generators (they come with SAP_BASIS 7.58); "
					+ "create the RAP objects with adt_create_object 'objects' instead.");
		}
		List<String> ids = GENERATORS.get(name);
		for (Element entry : AdtXml.elements(AdtXml.parse(feed), "entry")) {
			List<Element> idNodes = AdtXml.elements(entry, "id");
			String id = idNodes.isEmpty() ? "" : AdtXml.text(idNodes.get(0)).trim();
			offered.add(id);
			if (!ids.contains(id)) {
				continue;
			}
			Endpoint[] eps = new Endpoint[4];
			String[] rels = { "content", "validation", "preview", "" };
			for (int i = 0; i < rels.length; i++) {
				String rel = rels[i].isEmpty() ? REL : REL + "/" + rels[i];
				for (Element link : AdtXml.elements(entry, "link")) {
					if (!rel.equals(AdtXml.attr(link, "rel"))) {
						continue;
					}
					String path = hostPath(AdtXml.attr(link, "href"));
					String suffix = rels[i].isEmpty() ? id : id + "/" + rels[i];
					if (PREFIXES.stream().anyMatch(p -> path.equals(p + suffix)) && !AdtXml.attr(link, "type").isBlank()) {
						eps[i] = new Endpoint(path, AdtXml.attr(link, "type"));
					}
				}
				if (eps[i] == null) {
					throw new AdtException(502, "Generator " + id + " offers no usable '"
							+ (rels[i].isEmpty() ? "generator" : rels[i]) + "' endpoint; nothing was generated.");
				}
			}
			return new Generator(id, eps[0], eps[1], eps[2], eps[3]);
		}
		return null;
	}

	private static boolean sapOwned(String key) {
		return key.equals("sessionId") || key.endsWith("Orgn");
	}

	/**
	 * Changes from the caller merged into SAP's proposal: only keys SAP proposed,
	 * with the same shape; never {@code metadata}, the table name or SAP's own
	 * bookkeeping. The proposal's key order stays, SAP's parser depends on it.
	 */
	static JsonObject applyChanges(JsonObject proposal, JsonObject changes, String path) throws AdtException {
		JsonObject merged = proposal.deepCopy();
		for (Map.Entry<String, JsonElement> e : changes.entrySet()) {
			String key = e.getKey();
			String at = path.isEmpty() ? key : path + "." + key;
			JsonElement proposed = proposal.get(key);
			JsonElement value = e.getValue();
			if (at.equals("metadata")) {
				throw new AdtException(400, "'metadata' is set by Bella from 'package'; leave it out of 'changes'.");
			}
			if (proposed == null) {
				throw new AdtException(400, "'changes' key " + at + " is not in SAP's proposal; use the keys of the dry "
						+ "run's input" + (at.equals("input") ? " without the outer \"input\"" : "") + ".");
			}
			if (proposed.isJsonObject() != value.isJsonObject() || proposed.isJsonArray() || value.isJsonArray()) {
				throw new AdtException(400, "'changes' key " + at + " must keep the shape of SAP's proposal.");
			}
			if (List.of("referenceObjectName", "referencedObjectName").contains(key)
					&& !value.getAsString().equalsIgnoreCase(proposed.getAsString())) {
				throw new AdtException(400, "'changes' key " + at + " names the table; give another table as 'name'.");
			}
			if (sapOwned(key) && !value.equals(proposed)) {
				throw new AdtException(400, "'changes' key " + at + " is SAP's own; send only the names you change.");
			}
			merged.add(key, proposed.isJsonObject()
					? applyChanges(proposed.getAsJsonObject(), value.getAsJsonObject(), at) : value);
		}
		return merged;
	}

	/** The input sent to SAP: {@code metadata} first, with package and language. */
	static JsonObject input(JsonObject proposal, JsonObject changes, String pkg, String language) throws AdtException {
		JsonObject merged = applyChanges(proposal, changes, "");
		JsonObject metadata = merged.get("metadata") instanceof JsonObject m ? m.deepCopy() : new JsonObject();
		metadata.addProperty("package", pkg);
		metadata.addProperty("masterLanguage", language);
		JsonObject out = new JsonObject();
		out.add("metadata", metadata);
		merged.entrySet().stream().filter(e -> !e.getKey().equals("metadata")).forEach(e -> out.add(e.getKey(), e.getValue()));
		return out;
	}

	private static List<String[]> validate(AdtClient c, Generator g, String table, JsonObject input, String pkg,
			CancelToken cancel) throws IOException {
		AdtResponse r = c.exchange(AdtRequest.post(query(g.validation().path(), "referencedObject", tableUri(table),
				"package", pkg, "checks", CHECKS), g.validation().mediaType(), input.toString(), g.content().mediaType()),
				cancel);
		if (!r.ok()) {
			throw new AdtException(r.status(), "SAP's validation of the generator input failed: " + AdtErrors.message(r));
		}
		Document doc = AdtXml.parse(r.body());
		List<String[]> out = new ArrayList<>();
		// 8.16: validationMessage with severity and shorttext
		for (Element m : AdtXml.elements(doc, "validationMessage")) {
			String text = first(m, "shorttext");
			out.add(new String[] { first(m, "severity").toUpperCase(Locale.ROOT),
					(text.isEmpty() ? first(m, "longtext") : text).trim() });
		}
		// 7.58: asx:abap DATA with SEVERITY and SHORT_TEXT
		for (Element d : AdtXml.elements(doc, "DATA")) {
			out.add(new String[] { first(d, "SEVERITY").toUpperCase(Locale.ROOT), first(d, "SHORT_TEXT").trim() });
		}
		return out;
	}

	/** Text of the first child element, or the attribute of that name. */
	private static String first(Element e, String name) {
		List<Element> l = AdtXml.elements(e, name);
		return l.isEmpty() ? AdtXml.attr(e, name) : AdtXml.text(l.get(0)).trim();
	}

	private static List<Planned> preview(AdtClient c, Generator g, String table, JsonObject input, CancelToken cancel)
			throws IOException {
		AdtResponse r = c.exchange(AdtRequest.post(query(g.preview().path(), "referencedObject", tableUri(table)),
				g.preview().mediaType(), input.toString(), g.content().mediaType()), cancel);
		if (!r.ok()) {
			throw new AdtException(r.status(), "SAP's generator preview failed: " + AdtErrors.message(r));
		}
		List<Planned> out = new ArrayList<>();
		for (Element ref : AdtXml.elements(AdtXml.parse(r.body()), "objectReference")) {
			// 7.58: flat references, the operation in the description; 8.16: an Operation property of the object
			String op = AdtXml.attr(ref, "description");
			if (ref.getParentNode() instanceof Element parent && parent.getLocalName() != null
					&& parent.getLocalName().equals("object")) {
				op = "";
				for (Element p : AdtXml.elements(parent, "property")) {
					if ("Operation".equals(AdtXml.attr(p, "key"))) {
						op = AdtXml.text(p).trim();
					}
				}
			}
			out.add(new Planned(AdtXml.attr(ref, "type"), AdtXml.attr(ref, "name").toUpperCase(Locale.ROOT),
					hostPath(AdtXml.attr(ref, "uri")), op.toUpperCase(Locale.ROOT)));
		}
		// fail closed: an object without name or URI would escape the checks and the read-back
		if (out.isEmpty() || out.stream().anyMatch(p -> p.type().isBlank() || p.name().isBlank() || p.uri().isBlank()
				|| !p.uri().startsWith("/sap/bc/adt/") || p.uri().contains(".."))) {
			throw new AdtException(502, "SAP returned an empty or incomplete generator preview; nothing was generated.");
		}
		return out;
	}

	/** Metadata of an object, {@code null} on 404. */
	private static String readOrNull(AdtClient c, String uri, CancelToken cancel) throws IOException {
		return AdtDiagnostics.getOrNull(c, uri, "application/*", cancel);
	}

	/**
	 * Checks and, unless {@code dryRun}, runs the generator once.
	 *
	 * @param generator ui or webapi
	 * @param pkg       target package (upper case); $TMP if empty
	 * @param transport request for a package that records changes
	 * @param changes   renames as JSON with keys of the dry run's input, or empty
	 */
	static Result generate(AdtClient c, String generator, String table, String pkg, String transport, String changes,
			String language, boolean dryRun, CancelToken cancel) throws IOException {
		String gen = generator == null ? "" : generator.trim().toLowerCase(Locale.ROOT).replace("-service", "")
				.replace("_service", "").replace("web_api", "webapi");
		if (!GENERATORS.containsKey(gen)) {
			return Result.error("Give 'generator': ui (OData UI service with draft) or webapi (OData Web API service).");
		}
		String tab = table == null ? "" : table.trim().toUpperCase(Locale.ROOT);
		String target = pkg == null || pkg.isBlank() ? "$TMP" : pkg.trim().toUpperCase(Locale.ROOT);
		String tr = transport == null || transport.isBlank() ? null : transport.trim().toUpperCase(Locale.ROOT);
		JsonObject overrides;
		try {
			JsonElement parsed = JsonParser.parseString(changes == null || changes.isBlank() ? "{}" : changes);
			overrides = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
		} catch (RuntimeException e) {
			overrides = null;
		}
		if (overrides == null) {
			return Result.error("'changes' is a JSON object with only the keys of the dry run's input to change.");
		}
		if (target.startsWith("$") && tr != null) {
			return Result.error("Package " + target + " is local and takes no transport request.");
		}
		// SAP's generator checks neither the package nor the request, so Bella does
		if (!target.startsWith("$")) {
			if (readOrNull(c, "/sap/bc/adt/packages/" + AdtObjectRef.encodeName(target), cancel) == null) {
				return Result.error("Package " + target + " does not exist.");
			}
			AdtClient.TransportCheck check = c.transportCheck("/sap/bc/adt/ddic/ddl/sources/zr_"
					+ AdtObjectRef.encodeName(tab), target, "I", cancel);
			if (!check.errors().isEmpty()) {
				return Result.error("SAP's transport check for package " + target + " failed: "
						+ String.join(" ", check.errors()));
			}
			boolean records = !check.local() && check.recordingRequired();
			if (!records && tr != null) {
				return Result.error("Package " + target + " records no changes and takes no transport request.");
			}
			if (records && tr == null) {
				return Result.error("Package " + target + " records changes: give 'transport', an open request of the "
						+ "developer (SAP's generator does not check it).");
			}
			if (records) {
				AdtTransportRequest request = c.transport(tr, cancel).orElse(null);
				if (request == null) {
					return Result.error(tr + " is no transport request (give the request, not a task).");
				}
				if (!List.of("D", "L").contains(request.status())) {
					return Result.error("Transport request " + tr + " is not modifiable (status " + request.status() + ").");
				}
			}
		}
		List<String> offered = new ArrayList<>();
		Generator g = find(c, gen, tab, offered, cancel);
		if (g == null) {
			return Result.error("SAP offers no " + gen + " service generator for " + tab + " (offered: "
					+ (offered.isEmpty() ? "none" : String.join(", ", offered)) + "). Check that the table exists and is "
					+ "active.");
		}
		String meta = readOrNull(c, tableUri(tab), cancel);
		if (meta == null) {
			return Result.error(tab + " is no database table; give an active database table (not a structure, view or "
					+ "CDS entity).");
		}
		if (meta.matches("(?s).*\\badtcore:version=\"new\".*")) {
			return Result.error("Table " + tab + " was never activated; activate it first.");
		}
		String proposalText = AdtDiagnostics.get(c, query(g.content().path(), "referencedObject", tableUri(tab),
				"package", target), g.content().mediaType(), cancel);
		JsonObject proposal;
		try {
			JsonElement p = JsonParser.parseString(proposalText);
			proposal = p.isJsonObject() ? p.getAsJsonObject() : null;
		} catch (RuntimeException e) {
			proposal = null;
		}
		if (proposal == null) {
			throw new AdtException(502, "SAP returned a generator proposal that is no JSON object.");
		}
		JsonObject in = input(proposal, overrides, target, language == null || language.isBlank() ? "EN"
				: language.trim().toUpperCase(Locale.ROOT));
		StringBuilder head = new StringBuilder("Generator ").append(g.id()).append(" for table ").append(tab)
				.append(", package ").append(target).append(tr == null ? "" : ", transport " + tr).append('\n');
		List<String[]> messages = validate(c, g, tab, in, target, cancel);
		// only an explicit OK passes; an empty or unknown answer never does
		if (messages.isEmpty() || messages.stream().anyMatch(m -> !m[0].equals("OK"))) {
			head.append("SAP's validation did not pass:\n");
			if (messages.isEmpty()) {
				head.append("- SAP returned no validation status.\n");
			}
			messages.stream().filter(m -> !m[0].equals("OK"))
					.forEach(m -> head.append("- ").append(m[0]).append(": ").append(m[1]).append('\n'));
			return Result.error(head + "Fix the problem (SAP reports one per call), e.g. rename an object with "
					+ "'changes', and run again with 'dry_run'.\nInput: " + in);
		}
		List<Planned> planned = preview(c, g, tab, in, cancel);
		List<String> notCreate = planned.stream().filter(p -> !p.operation().equals("CREATE"))
				.map(p -> p.type() + " " + p.name() + " (" + (p.operation().isBlank() ? "no operation" : p.operation()) + ")")
				.toList();
		if (!notCreate.isEmpty()) {
			return Result.error(head + "SAP's preview does not plan to create these objects, and Bella creates only new "
					+ "ones: " + String.join(", ", notCreate) + ". Rename them with 'changes'.\nInput: " + in);
		}
		List<String> existing = new ArrayList<>();
		for (Planned p : planned) {
			if (readOrNull(c, p.uri(), cancel) != null) {
				existing.add(p.type() + " " + p.name());
			}
		}
		if (!existing.isEmpty()) {
			return Result.error(head + "These objects exist already: " + String.join(", ", existing) + ". Rename them "
					+ "with 'changes' or delete them first.\nInput: " + in);
		}
		StringBuilder list = new StringBuilder();
		planned.forEach(p -> list.append("- ").append(p.type()).append(' ').append(p.name()).append('\n'));
		if (dryRun) {
			return Result.ok(head + "Dry run: SAP's validation passed; nothing was created. Planned objects:\n" + list
					+ "Input: " + in + "\nShow the developer these objects, then run again without 'dry_run'. To rename, "
					+ "pass 'changes' with only the keys to change (no outer \"input\").", planned);
		}
		String failure = null;
		try {
			// sent once: a lost answer must not create a second stack
			AdtResponse r = c.exchange(AdtRequest.post(query(g.run().path(), "referencedObject", tableUri(tab), "corrNr",
					tr), g.run().mediaType(), in.toString(), g.content().mediaType()), cancel);
			if (r.status() < 200 || r.status() > 299) {
				failure = "HTTP " + r.status() + ": " + AdtErrors.message(r);
			}
		} catch (IOException e) {
			failure = e.getMessage();
		}
		Set<String> onRequest = null;
		if (tr != null) {
			try {
				onRequest = new LinkedHashSet<>();
				for (AdtTransportRequest.Task t : c.transport(tr, cancel).map(AdtTransportRequest::tasks)
						.orElse(List.of())) {
					for (AdtTransportRequest.Entry e : t.objects()) {
						onRequest.add(e.type().toUpperCase(Locale.ROOT) + " " + e.name().toUpperCase(Locale.ROOT));
					}
				}
			} catch (IOException e) {
				onRequest = null;
			}
		}
		StringBuilder back = new StringBuilder();
		boolean allFound = true;
		for (Planned p : planned) {
			String state;
			try {
				String m = readOrNull(c, p.uri(), cancel);
				if (m == null) {
					state = "missing";
				} else if (!AdtClient.parsePackage(m).equals(target)) {
					state = "in another package";
				} else if (tr != null && onRequest == null) {
					state = "found, request unknown";
				} else if (onRequest != null && !onRequest.contains(p.type().replaceFirst("/.*", "") + " " + p.name())) {
					state = "not on " + tr;
				} else {
					state = "found";
				}
			} catch (IOException | RuntimeException e) {
				state = "unknown";
			}
			allFound &= state.equals("found");
			back.append("- ").append(p.type()).append(' ').append(p.name()).append(": ").append(state).append('\n');
		}
		if (failure != null) {
			return Result.error(head + "SAP's generation failed: " + failure + "\nBella deleted nothing. Read back:\n"
					+ back, planned);
		}
		if (!allFound) {
			return Result.error(head + "SAP accepted the run, but not every object was confirmed:\n" + back, planned);
		}
		String binding = planned.stream().filter(p -> p.type().startsWith("SRVB")).map(Planned::name).findFirst()
				.orElse(null);
		return Result.ok(head + "Generated (not published):\n" + back + (binding == null ? ""
				: "Publish the binding with adt_rap 'publish_srvb' name " + binding + ", then read it with adt_read_source "
						+ "type SRVB include service_info."), planned);
	}

	/** Outcome with the planned objects, for the caller's caches. */
	record Result(boolean error, String text, List<Planned> planned) {
		static Result error(String text) {
			return new Result(true, text, List.of());
		}

		static Result error(String text, List<Planned> planned) {
			return new Result(true, text, planned);
		}

		static Result ok(String text, List<Planned> planned) {
			return new Result(false, text, planned);
		}
	}
}
