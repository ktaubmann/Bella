package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import de.kiliantaubmann.bella.core.util.Json;

/**
 * Server-driven objects of newer releases (most from SAP_BASIS 8.16, some
 * also on 7.58): one generic contract for many types. The metadata is a
 * small XML document ({@code blue:blueSource}, for DTDC
 * {@code dtdc:dtdcSource}) at the object URI, the content is the
 * {@code source/main}, AFF JSON or CDS text depending on the type. Create
 * POSTs the metadata, the source follows with lock, PUT, unlock. Registry
 * and media types follow ARC-1 ({@code src/adt/server-driven.ts}, MIT),
 * verified there per type on 7.58, 8.16 and BTP.
 */
final class AdtServerDriven {

	private static final String BLUES_V1 = "application/vnd.sap.adt.blues.v1+xml";
	private static final String BLUES_V2 = "application/vnd.sap.adt.blues.v2+xml";
	private static final String BLUE = "blue:blueSource http://www.sap.com/wbobj/blue";

	/**
	 * One type: its collection, the {@code adtcore:type} of a create, the
	 * metadata media type, the root element with its namespace, whether the
	 * source is AFF JSON (else CDS text; the wrong one answers 415), whether
	 * the name goes into the URI in lower case, and whether a source is
	 * checked against SAP's schema first, because SAP drops what it does not
	 * accept without an error (maintenance objects, as ARC-1).
	 */
	record Type(String code, String collection, String label, String createType, String metadataType, String root,
			boolean json, boolean lowerCase, boolean schemaCheck) {

		String rootName() {
			return root.substring(0, root.indexOf(' '));
		}

		String namespace() {
			return root.substring(root.indexOf(' ') + 1);
		}
	}

	static final Map<String, Type> TYPES = new LinkedHashMap<>();
	static {
		add("DESD", "/sap/bc/adt/ddic/desd", "CDS logical external schema", "DESD/TYP", BLUES_V1, BLUE, true);
		add("DTSC", "/sap/bc/adt/ddic/dtsc/sources", "CDS static cache", "DTSC/TYP", BLUES_V1, BLUE, false);
		add("DTDC", "/sap/bc/adt/ddic/dtdc/sources", "CDS dynamic cache", "DTDC/DF",
				"application/vnd.sap.adt.ddic.dtdc.v1+xml", "dtdc:dtdcSource http://www.sap.com/adt/ddic/dtdcsources",
				false);
		add("DSFD", "/sap/bc/adt/ddic/dsfd/sources", "CDS scalar function definition", "DSFD/SCF", BLUES_V1, BLUE,
				false);
		add("DRTY", "/sap/bc/adt/ddic/drty/sources", "CDS type (simple type or enumeration)", "DRTY/STY", BLUES_V1,
				BLUE, false);
		add("CSNM", "/sap/bc/adt/csn/csnm", "Core Schema Notation model", "CSNM/TYP", BLUES_V1, BLUE, true);
		add("EVTB", "/sap/bc/adt/businessservices/evtbevb", "RAP event binding", "EVTB/EVB", BLUES_V1, BLUE, true);
		add("EVTO", "/sap/bc/adt/businessservices/evtoevo", "RAP event object", "EVTO/EVO", BLUES_V2, BLUE, true);
		add("COTA", "/sap/bc/adt/conn/commtargets", "communication target", "COTA/TYP", BLUES_V1, BLUE, true);
		add("UIAD", "/sap/bc/adt/fiori/uiad", "launchpad app descriptor item", "UIAD/TYP", BLUES_V2, BLUE, true);
		// SAP drops what it does not accept here too, so the source is checked against its schema (ARC-1 #1352)
		TYPES.put("APLO", new Type("APLO", "/sap/bc/adt/applicationlog/objects", "application log object", "APLO/TYP",
				BLUES_V1, BLUE, true, false, true));
		add("SAJC", "/sap/bc/adt/applicationjob/catalogs", "application job catalog entry", "SAJC", BLUES_V2, BLUE,
				true);
		add("SAJT", "/sap/bc/adt/applicationjob/templates", "application job template", "SAJT", BLUES_V2, BLUE,
				true);
		// SAP object type and its node types (RAP business object modeling); the type is activated before its root node
		add("RONT", "/sap/bc/adt/businessobjects/rontrot", "SAP object type", "RONT/ROT", BLUES_V2, BLUE, true);
		add("NONT", "/sap/bc/adt/businessobjects/nontnot", "SAP object node type", "NONT/NOT", BLUES_V2, BLUE, true);
		add("TABL/DTI", AdtTableIndex.COLLECTION, "secondary index of a table", "TABL/DTI", BLUES_V1, BLUE, true);
		// written since ARC-1 1.11 (7.58, 8.16, BTP); names in lower case, the source checked against SAP's schema
		TYPES.put("SMBC", new Type("SMBC", "/sap/bc/adt/bct/smbctyp", "business configuration maintenance object",
				"SMBC/TYP", BLUES_V1, BLUE, true, true, true));
	}

	private static void add(String code, String collection, String label, String createType, String metadataType,
			String root, boolean json) {
		TYPES.put(code, new Type(code, collection, label, createType, metadataType, root, json, false, false));
	}

	private AdtServerDriven() {
	}

	/** The type of a code (EVTB or EVTB/EVB), {@code null} for other types. */
	static Type type(String code) {
		if (code == null) {
			return null;
		}
		String c = code.trim().toUpperCase(Locale.ROOT);
		if (c.equals("INDEX") || TYPES.containsKey(c)) {
			return TYPES.get(c.equals("INDEX") ? "TABL/DTI" : c);
		}
		return TYPES.get(c.contains("/") ? c.substring(0, c.indexOf('/')) : c);
	}

	/** The type an object URI belongs to, {@code null} for other URIs. */
	static Type ofUri(String uri) {
		for (Type t : TYPES.values()) {
			if (uri != null && uri.startsWith(t.collection() + "/")) {
				return t;
			}
		}
		return null;
	}

	/**
	 * Object URI with the name in upper case, as ARC-1 sends it; maintenance
	 * objects in lower case, as verified there.
	 */
	static String uri(Type t, String name) {
		if (t.code().equals("TABL/DTI")) {
			return AdtTableIndex.uri(name);
		}
		return t.collection() + "/" + (t.lowerCase() ? AdtObjectRef.encodeName(name)
				: URLEncoder.encode(name.trim().toUpperCase(Locale.ROOT), StandardCharsets.UTF_8));
	}

	/** Content-Type of a source PUT. */
	static String sourceType(Type t) {
		return t.json() ? "application/json" : "text/plain; charset=utf-8";
	}

	/** Short help when a system answers 404 for a whole type. */
	static String unavailable(Type t) {
		return t.code() + " (" + t.label() + ") is not available through ADT on this system. These types come with "
				+ "newer releases: most with SAP_BASIS 8.16 (ABAP Platform 2025); DTDC, DSFD, DRTY, EVTB, APLO, SAJC, "
				+ "SAJT and table indexes (TABL/DTI) also with 7.58.";
	}

	/**
	 * The create body. No master language: SAP ignores it for these types and
	 * takes the logon language. Job catalogs and templates need the class or
	 * catalog they are made from already in the create (ARC-1, 7.58).
	 */
	static String createXml(Type t, String name, String description, String pkg, String source) throws AdtException {
		String extra = "";
		if (t.code().equals("SAJC") || t.code().equals("SAJT")) {
			String field = t.code().equals("SAJC") ? "className" : "catalogName";
			String reference = generalInformation(source, field);
			if (reference == null) {
				throw new AdtException(400, "Creating " + t.code() + " needs 'source' with generalInformation." + field
						+ " (AFF JSON).");
			}
			JsonObject props = new JsonObject();
			props.addProperty(field, reference);
			extra = "\n  <blue:additionalCreationProperties><adtcore:content adtcore:type=\"application/vnd.sap.adt."
					+ "objecttype.new.content.additional.v1+json\">" + AdtXml.escape(Json.GSON.toJson(props))
					+ "</adtcore:content></blue:additionalCreationProperties>";
		}
		if (t.code().equals("TABL/DTI")) {
			extra = AdtTableIndex.containerRef(name);
		}
		String prefix = t.rootName().substring(0, t.rootName().indexOf(':'));
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<" + t.rootName() + " xmlns:" + prefix + "=\""
				+ t.namespace() + "\" xmlns:adtcore=\"http://www.sap.com/adt/core\" adtcore:type=\"" + t.createType()
				+ "\" adtcore:name=\"" + AdtXml.escape(name.trim().toUpperCase(Locale.ROOT)) + "\" adtcore:description=\""
				+ AdtXml.escape(description == null ? "" : description) + "\">\n  <adtcore:packageRef adtcore:name=\""
				+ AdtXml.escape(pkg) + "\"/>" + extra + "\n</" + t.rootName() + ">";
	}

	private static String generalInformation(String source, String field) {
		try {
			JsonElement e = Json.GSON.fromJson(source == null ? "" : source, JsonElement.class);
			JsonObject info = e != null && e.isJsonObject() ? Json.obj(e.getAsJsonObject(), "generalInformation") : null;
			String value = Json.str(info, field);
			return value == null || value.isBlank() ? null : value.trim();
		} catch (JsonParseException notJson) {
			return null;
		}
	}

	/** Refuses a JSON type's source that is no JSON object before anything is written. */
	static void checkSource(Type t, String source) throws AdtException {
		if (!t.json() || source == null) {
			return;
		}
		try {
			JsonElement e = Json.GSON.fromJson(source, JsonElement.class);
			if (e == null || !e.isJsonObject()) {
				throw new AdtException(400, t.code() + " takes its source as an AFF JSON object.");
			}
		} catch (JsonParseException e) {
			throw new AdtException(400, t.code() + " takes its source as AFF JSON, which this is not: " + e.getMessage());
		}
	}

	private static final String SCHEMA_TYPES = "application/vnd.sap.adt.serverdriven.schema.v1+json; "
			+ "framework=objectTypes.v1, application/vnd.sap.adt.objecttypeschema.v1+json";
	private static final int MAX_SCHEMA_PROBLEMS = 20;

	/**
	 * Checks a source against SAP's schema for the object ({@code base} is
	 * the object URI, for a create the collection's {@code $new}) before
	 * anything is written. Only type, const, enum, maxLength, properties,
	 * additionalProperties and items are looked at; no pattern runs.
	 *
	 * @return a note when SAP serves no schema, empty when the source fits
	 * @throws AdtException naming every problem (at most 20), nothing written
	 */
	static String checkSchema(AdtClient c, Type t, String base, String name, String source,
			de.kiliantaubmann.bella.core.util.CancelToken cancel) throws IOException {
		if (!t.schemaCheck() || source == null || source.isBlank()) {
			return "";
		}
		AdtResponse r = c.exchange(AdtRequest.get(base + "/schema", SCHEMA_TYPES), cancel);
		if (r.status() == 404 || r.status() == 406) {
			return "\nSAP's schema for " + t.code() + " could not be read; values SAP does not accept may have been "
					+ "dropped. Read the source back to compare.";
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), "Could not read SAP's schema for " + name + ": " + AdtErrors.message(r)
					+ " Nothing was written.");
		}
		JsonElement schema;
		try {
			schema = Json.GSON.fromJson(r.body(), JsonElement.class);
		} catch (JsonParseException e) {
			schema = null;
		}
		if (schema == null || !schema.isJsonObject() || !"object".equals(Json.str(schema.getAsJsonObject(), "type"))
				|| !(schema.getAsJsonObject().get("properties") instanceof JsonObject)) {
			throw new AdtException(502, "SAP did not return the expected object schema for " + name + "; nothing was "
					+ "written.");
		}
		java.util.List<String> problems = new java.util.ArrayList<>();
		walk(schema.getAsJsonObject(), Json.GSON.fromJson(source, JsonElement.class), "", problems);
		if (!problems.isEmpty()) {
			throw new AdtException(400, "The source of " + name + " does not match SAP's schema for " + t.code()
					+ "; nothing was written:\n- " + String.join("\n- ", problems));
		}
		return "";
	}

	private static boolean typeMatches(String type, JsonElement v) {
		if (type == null) {
			return true;
		}
		return switch (type) {
		case "object" -> v != null && v.isJsonObject();
		case "array" -> v != null && v.isJsonArray();
		case "string" -> v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString();
		case "boolean" -> v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean();
		case "integer" -> v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()
				&& v.getAsDouble() == Math.rint(v.getAsDouble());
		case "number" -> v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber();
		default -> true;
		};
	}

	private static void walk(JsonObject node, JsonElement data, String path, java.util.List<String> problems) {
		if (problems.size() >= MAX_SCHEMA_PROBLEMS) {
			return;
		}
		String at = path.isEmpty() ? "/" : path;
		JsonElement type = node.get("type");
		if (type != null && type.isJsonPrimitive() && !typeMatches(type.getAsString(), data)) {
			problems.add(at + ": expected " + type.getAsString());
			return;
		}
		JsonElement constant = node.get("const");
		if (constant != null && constant.isJsonPrimitive() && constant.getAsJsonPrimitive().isString()
				&& !constant.equals(data)) {
			problems.add(at + ": expected " + constant);
			return;
		}
		if (node.get("enum") instanceof com.google.gson.JsonArray allowed) {
			boolean ok = false;
			for (JsonElement a : allowed) {
				ok |= a.equals(data);
			}
			if (!ok) {
				java.util.List<String> values = new java.util.ArrayList<>();
				allowed.forEach(a -> values.add(a.isJsonPrimitive() ? a.getAsString() : a.toString()));
				problems.add(at + ": " + data + " is not allowed. Allowed values: " + String.join(", ", values));
			}
		}
		// SAP counts field lengths in UTF-16 code units, as Java does
		JsonElement max = node.get("maxLength");
		if (max != null && max.isJsonPrimitive() && max.getAsJsonPrimitive().isNumber() && data != null
				&& data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()
				&& data.getAsString().length() > max.getAsInt()) {
			problems.add(at + ": longer than " + max.getAsInt() + " UTF-16 code units");
		}
		if (data != null && data.isJsonObject()) {
			JsonObject props = node.get("properties") instanceof JsonObject p ? p : new JsonObject();
			boolean closed = node.get("additionalProperties") != null
					&& node.get("additionalProperties").isJsonPrimitive()
					&& !node.get("additionalProperties").getAsBoolean();
			for (Map.Entry<String, JsonElement> e : data.getAsJsonObject().entrySet()) {
				if (problems.size() >= MAX_SCHEMA_PROBLEMS) {
					break;
				}
				if (props.get(e.getKey()) instanceof JsonObject child) {
					walk(child, e.getValue(), path + "/" + e.getKey(), problems);
				} else if (closed) {
					problems.add(at + ": unknown property \"" + e.getKey() + "\"");
				}
			}
		}
		if (data != null && data.isJsonArray() && node.get("items") instanceof JsonObject items) {
			int i = 0;
			for (JsonElement item : data.getAsJsonArray()) {
				if (problems.size() >= MAX_SCHEMA_PROBLEMS) {
					break;
				}
				walk(items, item, path + "/" + i++, problems);
			}
		}
	}

	/** Header line of a read: name, description, package, version. */
	static String header(Type t, String metadataXml) throws IOException {
		Document d = AdtXml.parse(metadataXml);
		Element root = d.getDocumentElement();
		String pkg = "";
		for (Element e : AdtXml.elements(d, "packageRef")) {
			pkg = AdtXml.attr(e, "name");
			break;
		}
		String version = AdtXml.attr(root, "version");
		return t.code() + " " + AdtXml.attr(root, "name") + " (" + t.label() + ")"
				+ (AdtXml.attr(root, "description").isEmpty() ? "" : ": " + AdtXml.attr(root, "description"))
				+ (pkg.isEmpty() ? "" : ", package " + pkg) + (version.isEmpty() ? "" : ", " + version) + ". Source ("
				+ (t.json() ? "AFF JSON" : "CDS") + "; change it with adt_write_source"
				+ "):";
	}
}
