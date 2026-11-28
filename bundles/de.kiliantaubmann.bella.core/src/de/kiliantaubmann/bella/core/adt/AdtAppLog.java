package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import de.kiliantaubmann.bella.core.util.CancelToken;

/**
 * One saved application log (SLG1) read through SAP's own service
 * {@code APL_LOG_MANAGEMENT_SRV}, so SAP renders the messages and checks the
 * developer's authorization. Contract follows ARC-1
 * ({@code src/adt/application-log.ts}, MIT): an exact 20-digit log number,
 * pages of at most 100 messages, and an unexpected answer is refused as a
 * whole instead of shown in part.
 */
final class AdtAppLog {

	static final String SERVICE = "/sap/opu/odata/sap/APL_LOG_MANAGEMENT_SRV/";
	static final int MAX_ROWS = 100;
	static final int MAX_OFFSET = 5_000;

	private AdtAppLog() {
	}

	private static AdtException invalid() {
		return new AdtException(502, "SAP's application-log service answered unexpectedly; nothing of it is shown.");
	}

	private record Page(List<JsonObject> rows, boolean more) {
	}

	private static Page page(AdtClient c, String path, int maximum, CancelToken cancel) throws IOException {
		AdtResponse r = c.exchange(AdtRequest.get(SERVICE + path, "application/json"), cancel);
		if (r.status() == 404 && path.startsWith("ApplicationLogOverviewSet?")) {
			throw new AdtException(404, "This system has no application-log service (APL_LOG_MANAGEMENT_SRV); "
					+ "look at the log in SLG1.");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		JsonObject d;
		try {
			JsonElement root = JsonParser.parseString(r.body());
			d = root.isJsonObject() && root.getAsJsonObject().get("d") instanceof JsonObject o ? o : null;
		} catch (RuntimeException e) {
			throw invalid();
		}
		if (d == null || !(d.get("results") instanceof JsonArray results) || results.size() > maximum) {
			throw invalid();
		}
		List<JsonObject> rows = new ArrayList<>();
		for (JsonElement e : results) {
			if (!e.isJsonObject()) {
				throw invalid();
			}
			rows.add(e.getAsJsonObject());
		}
		JsonElement next = d.get("__next");
		if (next != null && (!next.isJsonPrimitive() || next.getAsString().isEmpty() || rows.isEmpty())) {
			throw invalid();
		}
		return new Page(rows, next != null);
	}

	private static String string(JsonObject row, String field) throws AdtException {
		JsonElement e = row.get(field);
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
			throw invalid();
		}
		return e.getAsString();
	}

	private static boolean bool(JsonObject row, String field) throws AdtException {
		JsonElement e = row.get(field);
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
			throw invalid();
		}
		return e.getAsBoolean();
	}

	private static String enc(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
	}

	/** Message types the log service filters by. */
	static final List<String> SEVERITIES = List.of("A", "E", "W", "I", "S");

	/**
	 * The severities to filter by: comma- or blank-separated, unique, each one
	 * of {@link #SEVERITIES}; empty for all messages.
	 */
	static List<String> severities(String given) throws AdtException {
		if (given == null || given.isBlank()) {
			return List.of();
		}
		List<String> out = new ArrayList<>();
		for (String part : given.trim().toUpperCase(java.util.Locale.ROOT).split("[\\s,;]+")) {
			if (!SEVERITIES.contains(part) || out.contains(part)) {
				throw new AdtException(400, "Give 'severities' as 1-5 unique values from A, E, W, I, S, e.g. A,E.");
			}
			out.add(part);
		}
		return out;
	}

	/** Header and one page of messages of the log, as text for the model. */
	static String read(AdtClient c, String logNumber, int maxRows, int offset, CancelToken cancel) throws IOException {
		return read(c, logNumber, maxRows, offset, null, cancel);
	}

	/**
	 * Header and one page of messages of the log, as text for the model; with
	 * {@code severities} (e.g. {@code A,E}) only messages of those types, as
	 * ARC-1 filters them.
	 */
	static String read(AdtClient c, String logNumber, int maxRows, int offset, String severities, CancelToken cancel)
			throws IOException {
		List<String> types = severities(severities);
		String number = logNumber == null ? "" : logNumber.trim();
		if (!number.matches("\\d{20}") || maxRows < 1 || maxRows > MAX_ROWS || offset < 0 || offset > MAX_OFFSET) {
			throw new AdtException(400, "Give the exact 20-digit 'log_number' (SLG1), 'max_rows' 1-" + MAX_ROWS
					+ " and 'offset' 0-" + MAX_OFFSET + ".");
		}
		// the log number filters the overview only; the message set has no such field
		Page overview = page(c, "ApplicationLogOverviewSet?" + "$filter=" + enc("LogNumber eq '" + number + "'")
				+ "&$top=2&$format=json", 2, cancel);
		if (overview.more() || overview.rows().size() > 1) {
			throw invalid();
		}
		if (overview.rows().isEmpty()) {
			return "No saved log " + number + " is visible to you. That does not prove it does not exist (it may be "
					+ "deleted, archived or not authorized).";
		}
		JsonObject header = overview.rows().get(0);
		if (!string(header, "LogNumber").equals(number)) {
			throw invalid();
		}
		String handle = string(header, "LogHandle");
		if (!handle.matches("[\\x21-\\x7e]{22}")) {
			throw invalid();
		}
		// the key SAP returned, never a URL from the answer; escaped for OData and the URL
		String key = enc(handle.replace("'", "''")).replace("'", "%27");
		// built only from the checked types, never from the caller's text
		String filter = types.isEmpty() ? ""
				: "&$filter=" + enc(String.join(" or ", types.stream().map(t -> "Type eq '" + t + "'").toList()));
		Page messages = page(c, "ApplicationLogOverviewSet('" + key + "')/ApplicationLogMessageSet?$top="
				+ (maxRows + 1) + "&$skip=" + offset + filter + "&$format=json", maxRows + 1, cancel);
		StringBuilder sb = new StringBuilder("Application log ").append(number).append(": object ")
				.append(string(header, "Object")).append(" / ").append(string(header, "SubObject"));
		String external = string(header, "ExternalNumber");
		sb.append(external.isBlank() ? "" : ", external number " + external).append(", severity ")
				.append(string(header, "Severity")).append(", created ").append(string(header, "CreatedAt"));
		JsonElement total = header.get("MessageTotalCount");
		if (total != null) {
			if (!total.isJsonPrimitive() || !total.getAsJsonPrimitive().isNumber() || total.getAsDouble() < 0
					|| total.getAsDouble() != Math.rint(total.getAsDouble())) {
				throw invalid();
			}
			sb.append(", ").append(total.getAsLong()).append(" messages in all");
		}
		sb.append(types.isEmpty() ? "" : "; only types " + String.join(", ", types) + " are shown").append('\n');
		Set<String> numbers = new HashSet<>();
		int shown = 0;
		for (JsonObject m : messages.rows()) {
			String no = string(m, "MessageNumber");
			if (!string(m, "LogHandle").equals(handle) || !no.matches("\\d{6}") || !numbers.add(no)) {
				throw invalid();
			}
			String type = string(m, "Type");
			if (!types.isEmpty() && !types.contains(type)) {
				throw invalid();
			}
			String text = string(m, "Text");
			// positions 1-5 hold the log's own context fields; shown only when SAP sends all of them
			List<String> context = new ArrayList<>();
			for (int i = 1; i <= 5; i++) {
				if (m.has("ContextField" + i)) {
					context.add(string(m, "ContextField" + i));
				}
			}
			String level = m.has("DetailLevel") ? string(m, "DetailLevel") : "";
			String time = string(m, "Timestamp");
			boolean longText = bool(m, "HasLongText");
			boolean details = bool(m, "HasDetailText");
			if (shown++ < maxRows) {
				sb.append(no).append(' ').append(type).append(' ').append(time).append(": ").append(text)
						.append(longText ? " [long text in SLG1]" : "").append(details ? " [details in SLG1]" : "")
						.append(level.isBlank() ? "" : " [level " + level + "]")
						.append(context.size() == 5 && context.stream().anyMatch(x -> !x.isBlank())
								? " [context " + String.join(" | ", context) + "]" : "")
						.append('\n');
			}
		}
		boolean more = messages.rows().size() > maxRows || messages.more();
		int next = offset + Math.min(messages.rows().size(), maxRows);
		if (more) {
			sb.append(next <= MAX_OFFSET ? "More messages: read on with 'offset' " + next + "."
					: "More messages than " + MAX_OFFSET + "; look at the rest in SLG1.").append('\n');
		}
		return sb.append("Pages are read one by one; the log can change in between.").toString();
	}
}
