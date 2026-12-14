package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * Runtime diagnostics through ADT: system messages, gateway errors, ABAP
 * profiler traces, the SQL trace (ST05), the authorization trace and ATC
 * variants. Endpoints follow ARC-1 ({@code src/adt/diagnostics.ts},
 * {@code src/adt/authorization-trace.ts}, {@code src/adt/atc.ts}, MIT).
 */
final class AdtDiagnostics {

	static final String TRACES = "/sap/bc/adt/runtime/traces/abaptraces";
	static final String ST05_STATE = "/sap/bc/adt/st05/trace/state";
	static final String ST05_STATE_TYPE = "application/vnd.sap.adt.perf.trace.state.v1+xml";
	static final String FEED = "application/atom+xml;type=feed";
	/** Characters of a diagnostic result handed to the model at most. */
	static final int MAX_CHARS = 20_000;

	private AdtDiagnostics() {
	}

	static String get(AdtClient c, String path, String accept, CancelToken cancel) throws IOException {
		String body = getOrNull(c, path, accept, cancel);
		if (body == null) {
			throw new AdtException(404, "Not available on this system (" + path.replaceFirst("\\?.*", "") + ").");
		}
		return body;
	}

	/** Like {@link #get}, but {@code null} on 404, for callers with a fallback. */
	static String getOrNull(AdtClient c, String path, String accept, CancelToken cancel) throws IOException {
		AdtResponse r = c.exchange(AdtRequest.get(path, accept), cancel);
		if (r.status() == 404) {
			return null;
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return r.body() == null ? "" : r.body();
	}

	// ---- generic readable text from feeds, XML and JSON --------------------------

	/** One line per Atom entry: title, id, time, author and summary. */
	static String atom(String xml, int max) throws IOException {
		if (xml.isBlank()) {
			return "No entries.";
		}
		StringBuilder sb = new StringBuilder();
		int n = 0;
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "entry")) {
			if (n++ == max) {
				sb.append("… more entries not shown\n");
				break;
			}
			sb.append("- ").append(child(e, "title"));
			String updated = child(e, "updated");
			if (!updated.isEmpty()) {
				sb.append(" | ").append(updated);
			}
			List<Element> names = AdtXml.elements(e, "name");
			if (!names.isEmpty()) {
				sb.append(" | ").append(names.get(0).getTextContent().trim());
			}
			String summary = child(e, "summary");
			if (!summary.isEmpty()) {
				sb.append(" | ").append(summary.replaceAll("\\s+", " "));
			}
			String id = child(e, "id");
			if (!id.isEmpty()) {
				sb.append(" | id ").append(id);
			}
			sb.append('\n');
		}
		return n == 0 ? "No entries." : sb.toString();
	}

	/** Elements with attributes or text, one per line, as {@code name: attr=value …}; for analysis results. */
	static String compact(String xml, int maxLines) throws IOException {
		if (xml.isBlank()) {
			return "Empty.";
		}
		StringBuilder sb = new StringBuilder();
		int[] lines = { 0 };
		walk(AdtXml.parse(xml).getDocumentElement(), sb, lines, maxLines);
		return sb.isEmpty() ? "Empty." : sb.toString();
	}

	private static void walk(Element e, StringBuilder sb, int[] lines, int max) {
		if (lines[0] >= max) {
			return;
		}
		NamedNodeMap attrs = e.getAttributes();
		boolean hasChildElements = false;
		for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element) {
				hasChildElements = true;
				break;
			}
		}
		StringBuilder line = new StringBuilder();
		for (int i = 0; i < attrs.getLength(); i++) {
			Node a = attrs.item(i);
			String name = a.getLocalName() == null ? a.getNodeName() : a.getLocalName();
			if (a.getNodeName().startsWith("xmlns") || a.getNodeValue().isBlank()) {
				continue;
			}
			line.append(' ').append(name).append('=').append(a.getNodeValue());
		}
		String text = hasChildElements ? "" : e.getTextContent().trim();
		if (!line.isEmpty() || !text.isEmpty()) {
			sb.append(local(e)).append(':').append(line).append(text.isEmpty() ? "" : " " + text).append('\n');
			lines[0]++;
			if (lines[0] == max) {
				sb.append("… cut after ").append(max).append(" lines\n");
				return;
			}
		}
		for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element c) {
				walk(c, sb, lines, max);
			}
		}
	}

	/** JSON pretty-printed and cut, for OData and gCTS answers. */
	static String json(String body) {
		String text;
		try {
			JsonElement e = JsonParser.parseString(body);
			text = Json.PRETTY.toJson(e);
		} catch (JsonSyntaxException e) {
			text = body;
		}
		return cut(text);
	}

	static String cut(String text) {
		return text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) + "\n… (cut after " + MAX_CHARS + " characters)"
				: text;
	}

	static String local(Element e) {
		return e.getLocalName() == null ? e.getNodeName() : e.getLocalName();
	}

	static String child(Element parent, String localName) {
		for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element e && localName.equals(local(e))) {
				return e.getTextContent().trim();
			}
		}
		return "";
	}

	// ---- profiler traces -------------------------------------------------------

	static final List<String> PROCESS_TYPES = List.of("any", "http", "dialog", "batch", "rfc");
	static final List<String> OBJECT_TYPES = List.of("any", "url", "transaction", "report", "functionmodule");

	/**
	 * Arms a profiler trace: capture parameters first (their id comes back in
	 * the Location header), then the request saying whose next execution of
	 * what is traced.
	 */
	static String startTrace(AdtClient c, String user, String client, String processType, String objectType,
			boolean sqlTrace, int maxExecutions, int expiresHours, String description, CancelToken cancel)
			throws IOException {
		String process = processType == null || processType.isBlank() ? "http" : processType.toLowerCase(Locale.ROOT);
		String object = objectType == null || objectType.isBlank() ? defaultObject(process)
				: objectType.toLowerCase(Locale.ROOT).replace("function_module", "functionmodule");
		if (!PROCESS_TYPES.contains(process) || !OBJECT_TYPES.contains(object)) {
			throw new AdtException(400, "process_type is one of " + PROCESS_TYPES + ", object_type one of "
					+ OBJECT_TYPES + ".");
		}
		String params = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
				+ "<trc:parameters xmlns:trc=\"http://www.sap.com/adt/runtime/traces/abaptraces\">\n"
				+ "  <trc:allMiscAbapStatements value=\"false\"/>\n  <trc:allProceduralUnits value=\"true\"/>\n"
				+ "  <trc:allInternalTableEvents value=\"false\"/>\n  <trc:allDynproEvents value=\"false\"/>\n"
				+ "  <trc:description value=\"" + AdtXml.escape(description) + "\"/>\n  <trc:aggregate value=\"true\"/>\n"
				+ "  <trc:explicitOnOff value=\"false\"/>\n  <trc:withRfcTracing value=\"false\"/>\n"
				+ "  <trc:allSystemKernelEvents value=\"false\"/>\n  <trc:sqlTrace value=\"" + sqlTrace + "\"/>\n"
				+ "  <trc:allDbEvents value=\"" + sqlTrace + "\"/>\n  <trc:maxSizeForTraceFile value=\"100\"/>\n"
				+ "  <trc:maxTimeForTracing value=\"600\"/>\n</trc:parameters>";
		AdtResponse p = c.exchange(AdtRequest.post(TRACES + "/parameters", "application/xml", params, "application/xml"),
				cancel);
		if (!p.ok()) {
			throw new AdtException(p.status(), "Could not store the trace parameters: " + AdtErrors.message(p));
		}
		String parametersId = p.header("Location");
		if (parametersId == null || parametersId.isBlank()) {
			throw new AdtException(500, "SAP returned no id for the trace parameters.");
		}
		String expires = Instant.now().plus(Math.max(1, expiresHours), ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS)
				.toString();
		String query = "server=*&description=" + AdtClient.enc(description) + "&traceUser="
				+ AdtClient.enc(user.toUpperCase(Locale.ROOT)) + "&traceClient=" + AdtClient.enc(client == null ? "" : client)
				+ "&processType=" + AdtClient.enc(TRACES + "/processtypes/" + process) + "&objectType="
				+ AdtClient.enc(TRACES + "/objecttypes/" + object) + "&expires=" + AdtClient.enc(expires)
				+ "&maximalExecutions=" + Math.max(1, maxExecutions) + "&parametersId=" + AdtClient.enc(parametersId);
		AdtResponse r = c.exchange(AdtRequest.post(TRACES + "/requests?" + query, "application/xml", "", "application/xml"),
				cancel);
		if (!r.ok()) {
			throw new AdtException(r.status(), "Could not arm the trace: " + AdtErrors.message(r));
		}
		return atom(r.body(), 5);
	}

	private static String defaultObject(String process) {
		return switch (process) {
		case "http" -> "url";
		case "dialog" -> "transaction";
		case "batch" -> "report";
		case "rfc" -> "functionmodule";
		default -> "any";
		};
	}

	/**
	 * An id from a tool argument as path segments of an ADT URL, so that it cannot
	 * address another resource (as ARC-1 fixed in GHSA-r7hv-jxhp-8xh8). The id is
	 * percent-decoded once and refused if it then holds a dot segment, a query,
	 * a fragment, a backslash or a control character, or a slash where only one
	 * segment is allowed; each segment is encoded again, so what SAP decodes is
	 * exactly the checked id.
	 *
	 * @param id       the id as given, plain or as it appears in an ADT URL
	 * @param segments whether the id may consist of several segments
	 * @param what     what the id names, for the error
	 */
	static String pathSegments(String id, boolean segments, String what) throws AdtException {
		String raw = id == null ? "" : id.trim();
		String decoded;
		try {
			// '+' stays a plus: only percent escapes are decoded
			decoded = java.net.URLDecoder.decode(raw.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			throw new AdtException(400, "Invalid " + what + ": " + raw);
		}
		boolean bad = decoded.isBlank() || decoded.contains("..") || decoded.matches("(?s).*[?#\\\\\\p{Cntrl}].*")
				|| !segments && decoded.contains("/");
		List<String> out = new ArrayList<>();
		for (String part : decoded.split("/", -1)) {
			bad |= part.isEmpty() || part.equals(".");
			out.add(AdtClient.enc(part).replace("+", "%20"));
		}
		if (bad) {
			throw new AdtException(400, "Invalid " + what + ": " + raw);
		}
		return String.join("/", out);
	}

	/**
	 * Part of a profiler trace's analysis: {@code hitlist}, {@code statements}
	 * or {@code dbAccesses}, one line per entry, at most {@code max} entries.
	 * SAP sends times and programs as child elements ({@code trc:grossTime},
	 * {@code trc:callingProgram}), not as attributes (ARC-1 #1308, verified on
	 * 7.50, 7.58 and 8.16). The call sequence ({@code statements}) exists only
	 * for traces that were not aggregated.
	 */
	static String traceAnalysis(AdtClient c, String traceId, String part, int max, CancelToken cancel)
			throws IOException {
		AdtResponse r = c.exchange(AdtRequest.get(TRACES + "/" + traceId + "/" + part, "application/xml"), cancel);
		if (!r.ok() && r.body() != null && r.body().contains("invalidRequestForAggregatedTraces")) {
			return "This trace is aggregated, so SAP keeps no call sequence for it ('statements'). Read part 'hitlist' "
					+ "(where the time goes) or 'db_accesses' (tables, counts, access times) instead.";
		}
		if (r.status() == 404) {
			throw new AdtException(404, "No trace " + traceId + ", or no " + part + " for it.");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return traceText(r.body(), part, max);
	}

	static String traceText(String xml, String part, int max) throws IOException {
		if (xml == null || xml.isBlank()) {
			return "Empty.";
		}
		org.w3c.dom.Document doc = AdtXml.parse(xml);
		String entry = switch (part) {
		case "hitlist" -> "entry";
		case "statements" -> "statement";
		default -> "dbAccess";
		};
		List<Element> entries = AdtXml.elements(doc, entry);
		if (entries.isEmpty()) {
			return cut(compact(xml, 300));
		}
		StringBuilder sb = new StringBuilder(switch (part) {
		case "hitlist" -> "Hit list (SAP's order, by net time; times in µs, % of the trace): hits | gross | net | "
				+ "what | called program | from\n";
		case "statements" -> "Call sequence (level | what | gross | net | program | from; times in µs):\n";
		default -> "DB accesses (table | statement | type | count, buffered | time total (database, application "
				+ "server) in µs, % of the trace | from)" + total(doc) + ":\n";
		});
		int n = 0;
		for (Element e : entries) {
			if (n == max) {
				sb.append("… ").append(entries.size() - max).append(" more of ").append(entries.size())
						.append(" not shown; raise max_results (up to 200) for more.\n");
				break;
			}
			n++;
			List<String> cols = new ArrayList<>();
			switch (part) {
			case "hitlist" -> {
				cols.add(AdtXml.attr(e, "hitCount"));
				cols.add(time(e, "grossTime"));
				cols.add(time(e, "traceEventNetTime"));
				cols.add(AdtXml.attr(e, "description").trim().replaceAll("\\s+", " "));
				cols.add(program(e, "calledProgram"));
				cols.add(program(e, "callingProgram"));
			}
			case "statements" -> {
				cols.add(AdtXml.attr(e, "callLevel"));
				cols.add((AdtXml.attr(e, "text").trim() + " " + AdtXml.attr(e, "variable").trim()).trim());
				cols.add(time(e, "grossTime"));
				cols.add(time(e, "traceEventNetTime"));
				cols.add(program(e, "calledProgram"));
				cols.add(program(e, "callingProgram"));
			}
			default -> {
				cols.add(AdtXml.attr(e, "tableName"));
				cols.add(AdtXml.attr(e, "statement"));
				cols.add(AdtXml.attr(e, "type"));
				cols.add(AdtXml.attr(e, "totalCount") + ", " + AdtXml.attr(e, "bufferedCount"));
				Element t = first(e, "accessTime");
				cols.add(t == null ? "" : AdtXml.attr(t, "total") + " (" + AdtXml.attr(t, "database") + ", "
						+ AdtXml.attr(t, "applicationServer") + ") " + AdtXml.attr(t, "ratioOfTraceTotal") + "%");
				cols.add(program(e, "callingProgram"));
			}
			}
			sb.append("- ").append(String.join(" | ", cols)).append('\n');
		}
		return cut(sb.toString());
	}

	private static String total(org.w3c.dom.Document doc) {
		String t = AdtXml.attr(doc.getDocumentElement(), "totalDbTime");
		return t.isBlank() ? "" : ", database time in total " + t + " µs";
	}

	/** The first child element of that local name, null if there is none. */
	private static Element first(Element e, String localName) {
		for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element child && localName.equals(child.getLocalName())) {
				return child;
			}
		}
		return null;
	}

	private static String time(Element e, String localName) {
		Element t = first(e, localName);
		return t == null ? "" : AdtXml.attr(t, "time") + " (" + AdtXml.attr(t, "percentage") + "%)";
	}

	/** Object and line of a program reference, else its ABAP program (context). */
	private static String program(Element e, String localName) {
		Element p = first(e, localName);
		if (p == null) {
			return "";
		}
		String name = AdtXml.attr(p, "name");
		String uri = AdtXml.attr(p, "uri");
		if (!name.isBlank()) {
			int line = AdtClient.lineOf(uri);
			return name + (line > 0 ? " line " + line : "");
		}
		return AdtXml.attr(p, "context");
	}

	/** Path of a trace request to cancel; only ids below the requests collection are accepted. */
	static String traceRequestPath(String id) throws AdtException {
		String prefix = TRACES + "/requests/";
		String raw = id == null ? "" : id.trim();
		String path = raw.startsWith("/") ? raw : prefix + raw;
		String tail = path.startsWith(prefix) ? path.substring(prefix.length()) : "";
		String decoded = java.net.URLDecoder.decode(tail, java.nio.charset.StandardCharsets.UTF_8);
		if (tail.isEmpty() || decoded.contains("/") || decoded.contains("..") || decoded.matches(".*[\\s?#\\\\].*")) {
			throw new AdtException(400, "Not a trace request id: " + id);
		}
		return path;
	}

	// ---- SQL trace (ST05) ------------------------------------------------------

	/** The ST05 state with the SQL trace switched on or off for all instances, optionally for one user. */
	static String withSqlTrace(String stateXml, boolean on, String user) {
		String body = stateXml.replaceAll("<ts:sqlOn>[^<]*</ts:sqlOn>", "<ts:sqlOn>" + on + "</ts:sqlOn>");
		if (user != null) {
			String u = user.trim();
			body = body.replaceAll("<ts:traceUser/>|<ts:traceUser>[^<]*</ts:traceUser>",
					u.isEmpty() ? "<ts:traceUser/>" : "<ts:traceUser>" + AdtXml.escape(u.toUpperCase(Locale.ROOT))
							+ "</ts:traceUser>");
		}
		return body;
	}

	// ---- authorization trace ---------------------------------------------------

	/** The SQL reading the long-term authorization trace (STUSERTRACE, table SUAUTHVALTRC). */
	static String authorizationTraceSql(String user, String authObject, boolean onlyFailures) throws AdtException {
		List<String> where = new ArrayList<>();
		if (user != null && !user.isBlank()) {
			where.add("username = '" + name(user) + "'");
		}
		if (authObject != null && !authObject.isBlank()) {
			where.add("object = '" + name(authObject) + "'");
		}
		if (onlyFailures) {
			where.add("rc <> 0");
		}
		return "SELECT username, object, rc, field1, field2, field3, field4, field5, abapprog, abapline, firstcall "
				+ "FROM suauthvaltrc" + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where))
				+ " ORDER BY firstcall DESCENDING";
	}

	private static String name(String s) throws AdtException {
		String n = s.trim().toUpperCase(Locale.ROOT);
		if (!n.matches("[A-Z0-9_/$*.-]{1,40}")) {
			throw new AdtException(400, "Invalid name " + s + ".");
		}
		return n;
	}

	/** Names of the items of a named item list (ATC variants, transport layers, targets). */
	static List<String[]> namedItems(String xml) throws IOException {
		List<String[]> out = new ArrayList<>();
		if (xml.isBlank()) {
			return out;
		}
		Set<String> seen = new LinkedHashSet<>();
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "namedItem")) {
			String name = child(e, "name");
			if (seen.add(name)) {
				out.add(new String[] { name, child(e, "description").replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ")
						.trim(), child(e, "data").replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim() });
			}
		}
		return out;
	}

	// ---- CDS, inactive objects, components ---------------------------------------------

	static final String CDS_TESTCASES = "/sap/bc/adt/aunit/dbtestdoubles/cds/testcases";

	/**
	 * SAP's suggested ABAP Unit test cases for a CDS view (CDS Test Double
	 * Framework): one per testable semantic (the view, each calculated field,
	 * each CAST or CASE). ARC-1 {@code getCdsTestCases}; not every system with
	 * SAP_BASIS 8.16 has the service (S/4HANA 2025 FPS01 lacks it).
	 */
	static String cdsTestCases(AdtClient c, String name, CancelToken cancel) throws IOException {
		String cds = name.trim().toUpperCase(Locale.ROOT);
		AdtResponse r = c.exchange(AdtRequest.get(CDS_TESTCASES + "?ddlsourceName=" + AdtClient.enc(cds),
				"application/vnd.sap.adt.aunit.dbtestdoubles.cds.testcases.v1+xml"), cancel);
		if (r.status() == 404) {
			throw new AdtException(404, "SAP's suggestions of CDS test cases are not available on this system ("
					+ CDS_TESTCASES + "). Write the test class with the CDS Test Double Framework yourself.");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return formatCdsTestCases(cds, r.body());
	}

	static String formatCdsTestCases(String cds, String xml) throws IOException {
		List<Element> cases = AdtXml.elements(AdtXml.parse(xml), "testCase");
		if (cases.isEmpty()) {
			return "SAP suggests no test cases for " + cds + ".";
		}
		StringBuilder sb = new StringBuilder("SAP's suggested test cases for ").append(cds).append(" (").append(cases.size())
				.append("; methods for a test class with the CDS Test Double Framework):\n");
		for (Element e : cases) {
			sb.append("- ").append(child(e, "testMethod"));
			String title = child(e, "title");
			String type = child(e, "semanticType");
			String field = child(e, "calculatedField");
			String scenario = child(e, "conditionScenario");
			sb.append(title.isEmpty() ? "" : " – " + title).append(type.isEmpty() ? "" : " [" + type + "]")
					.append(field.isEmpty() ? "" : ", field " + field).append(scenario.isEmpty() ? "" : ", " + scenario)
					.append('\n');
			String description = child(e, "description");
			if (!description.isEmpty()) {
				sb.append("  ").append(description.replaceAll("\\s+", " ")).append('\n');
			}
		}
		return sb.toString();
	}

	/** The native SQL CREATE statements a CDS view generates (ADT's "Show SQL CREATE Statement"; ARC-1 {@code cds_sql}). */
	static String cdsSql(AdtClient c, String name, CancelToken cancel) throws IOException {
		String cds = name.trim().toUpperCase(Locale.ROOT);
		AdtResponse r = c.exchange(AdtRequest.post("/sap/bc/adt/ddic/ddl/createstatements/" + AdtClient.enc(cds),
				"application/vnd.sap.adt.ddl.createStatements+xml", "", null), cancel);
		if (r.status() == 404 || r.status() == 405) {
			throw new AdtException(r.status(), "No SQL statements for " + cds + ": either it is no active CDS view, or "
					+ "the system has no such service (7.50).");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return formatCdsSql(cds, r.body());
	}

	static String formatCdsSql(String cds, String xml) throws IOException {
		StringBuilder sb = new StringBuilder();
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "createStatement")) {
			StringBuilder sql = new StringBuilder();
			for (Element st : AdtXml.elements(e, "statement")) {
				String text = st.getTextContent() == null ? "" : st.getTextContent().strip();
				if (!text.isEmpty()) {
					sql.append(sql.isEmpty() ? "" : "\n").append(text);
				}
			}
			if (sql.isEmpty()) {
				continue;
			}
			String name = AdtXml.attr(e, "name");
			String type = AdtXml.attr(e, "type");
			String state = AdtXml.attr(e, "state");
			sb.append("-- ").append(name.isEmpty() ? cds : name).append(type.isEmpty() ? "" : " (" + type + ")")
					.append(state.isEmpty() ? "" : ", " + state).append('\n').append(sql).append("\n\n");
		}
		return sb.isEmpty() ? "SAP returned no SQL statements for " + cds + "." : cut(sb.toString().strip());
	}

	/**
	 * The developer's inactive objects, as ADT's "Inactive Objects" view shows
	 * them: name, type, description, the user and the transport request.
	 */
	static String inactiveObjects(AdtClient c, CancelToken cancel) throws IOException {
		return formatInactive(get(c, "/sap/bc/adt/activation/inactiveobjects",
				"application/vnd.sap.adt.inactivectsobjects.v1+xml, application/xml;q=0.5", cancel));
	}

	static String formatInactive(String xml) throws IOException {
		List<String> lines = new ArrayList<>();
		if (!xml.isBlank()) {
			org.w3c.dom.Document doc = AdtXml.parse(xml);
			List<Element> entries = AdtXml.elements(doc, "entry");
			boolean rich = entries.stream().anyMatch(en -> AdtXml.elements(en, "object").stream()
					.anyMatch(o -> !AdtXml.elements(o, "ref").isEmpty()));
			for (Element entry : entries) {
				if (!rich) {
					break;
				}
				String transport = "";
				List<Element> tr = AdtXml.elements(entry, "transport");
				if (!tr.isEmpty() && !AdtXml.elements(tr.get(0), "ref").isEmpty()) {
					transport = AdtXml.attr(AdtXml.elements(tr.get(0), "ref").get(0), "name");
				}
				for (Element o : AdtXml.elements(entry, "object")) {
					List<Element> refs = AdtXml.elements(o, "ref");
					if (refs.isEmpty()) {
						continue;
					}
					lines.add(inactiveLine(refs.get(0), AdtXml.attr(o, "user"), "true".equalsIgnoreCase(AdtXml.attr(o,
							"deleted")), transport));
				}
			}
			if (!rich) {
				for (Element ref : AdtXml.elements(doc, "objectReference")) {
					lines.add(inactiveLine(ref, "", false, ""));
				}
			}
		}
		if (lines.isEmpty()) {
			return "No inactive objects.";
		}
		return "Inactive objects (" + lines.size() + "; saved, not activated):\n" + String.join("\n", lines);
	}

	private static String inactiveLine(Element ref, String user, boolean deleted, String transport) {
		String description = AdtXml.attr(ref, "description");
		return "- " + AdtXml.attr(ref, "name") + " (" + AdtXml.attr(ref, "type") + ")"
				+ (description.isEmpty() ? "" : " – " + description) + (user.isEmpty() ? "" : ", user " + user)
				+ (transport.isEmpty() ? "" : ", request " + transport) + (deleted ? ", deletion pending" : "");
	}

	/** The installed software components with release and support package. */
	static String components(AdtClient c, CancelToken cancel) throws IOException {
		return formatComponents(get(c, "/sap/bc/adt/system/components", FEED, cancel));
	}

	static String formatComponents(String xml) throws IOException {
		StringBuilder sb = new StringBuilder("Installed software components (release, support package):\n");
		int n = 0;
		for (Element entry : AdtXml.elements(AdtXml.parse(xml), "entry")) {
			String id = child(entry, "id");
			String[] parts = child(entry, "title").split(";", -1);
			String release = parts[0].trim();
			String sp = parts.length > 2 ? parts[1].trim() + (parts[2].isBlank() ? "" : " " + parts[2].trim()) : "";
			String description = parts.length > 3 ? parts[3].trim() : "";
			sb.append("- ").append(id).append(' ').append(release).append(sp.isBlank() ? "" : ", " + sp)
					.append(description.isEmpty() ? "" : " – " + description).append('\n');
			n++;
		}
		return n == 0 ? "The system lists no software components." : sb.toString();
	}
}
