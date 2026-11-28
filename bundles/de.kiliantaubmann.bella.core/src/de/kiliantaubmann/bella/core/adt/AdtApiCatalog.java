package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * API packages (SOD1) and API package assignments (SOD2) of the API catalog,
 * on premise: read with the assignments of a package, the ORD document and
 * the resource definitions (OpenAPI, EDMX, WSDL …) of an assignment, as
 * Eclipse's "ORD Document" and "Resource Definition" buttons; create, change
 * the writable fields under the lock, and delete through SAP's deletion
 * framework. Contract follows ARC-1 ({@code src/adt/api-packages.ts},
 * {@code src/adt/api-package-assignment.ts}, MIT), verified there on 7.58 and
 * 8.16; in Bella it was tested against a simulated backend only.
 */
final class AdtApiCatalog {

	static final String SOD1 = "/sap/bc/adt/aps/com/sod1";
	static final String SOD2 = "/sap/bc/adt/aps/com/sod2";
	static final String BLUES_V1 = "application/vnd.sap.adt.blues.v1+xml";
	private static final String ADTCORE = "http://www.sap.com/adt/core";

	/** Resource definition kinds, named by their content. */
	static final List<String> SPEC_KINDS = List.of("openapi", "edmx", "wsdl", "asyncapi", "sqlapi", "rfc", "unknown");

	private static final Map<String, List<String>> WRITABLE = Map.of("SOD1",
			List.of("description", "abbreviation", "alias", "namespace", "type", "isScopeDependent", "tags", "urls"),
			"SOD2", List.of("description", "apiPackage", "apiObject", "leadingBusinessObjectType", "documentationLink",
					"tags"));
	/** Keys of a read that a write skips, so a read can be sent back as it is. */
	private static final Map<String, List<String>> READ_ONLY = Map.of("SOD1", List.of("name", "package", "assignments"),
			"SOD2", List.of("name", "package", "apiKind", "apiDetails", "released"));
	private static final List<String> URL_FIELDS = List.of("technicalName", "displayName", "value", "version", "text");

	private AdtApiCatalog() {
	}

	/** SOD1 or SOD2 for a type given to a tool, else {@code null}. */
	static String type(String type) {
		String t = type == null ? "" : type.trim().toUpperCase(Locale.ROOT).replaceFirst("/.*", "");
		return t.equals("SOD1") || t.equals("SOD2") ? t : null;
	}

	static String collection(String type) {
		return type.equals("SOD1") ? SOD1 : SOD2;
	}

	/** Object URI: the name in lower case, as Eclipse sends it. */
	static String uri(String type, String name) {
		return collection(type) + "/" + AdtObjectRef.encodeName(name.trim());
	}

	static String typeOfUri(String uri) {
		return uri == null ? null : uri.startsWith(SOD1 + "/") ? "SOD1" : uri.startsWith(SOD2 + "/") ? "SOD2" : null;
	}

	private static String label(String type) {
		return type.equals("SOD1") ? "API package" : "API package assignment";
	}

	private static String get(AdtClient c, String path, String accept, String type, String name, CancelToken cancel)
			throws IOException {
		AdtResponse r = c.exchange(AdtRequest.get(path, accept), cancel);
		if (r.status() == 404) {
			throw new AdtException(404, "No " + label(type) + " (" + type + ") " + name.toUpperCase(Locale.ROOT)
					+ ". If the name is right, API packages may not be available through ADT on this system (on premise, "
					+ "from SAP_BASIS 7.58).");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return r.body();
	}

	/** Text of the first element of that local name below {@code e}, or its attribute. */
	private static String first(Element e, String name) {
		if (e == null) {
			return "";
		}
		List<Element> l = AdtXml.elements(e, name);
		return l.isEmpty() ? AdtXml.attr(e, name) : AdtXml.text(l.get(0)).trim();
	}

	private static Element content(Document d) {
		List<Element> l = AdtXml.elements(d, "content");
		return l.isEmpty() ? null : l.get(0);
	}

	private static String root(Document d, String type) throws AdtException {
		Element root = d.getDocumentElement();
		if (root == null || !type.equalsIgnoreCase(root.getLocalName()) || AdtXml.attr(root, "name").isEmpty()) {
			throw new AdtException(502, "SAP's answer is no " + label(type) + " (" + type + ") document.");
		}
		return AdtXml.attr(root, "name");
	}

	private static JsonArray list(Element content, String outer, String inner, List<String> fields) {
		JsonArray out = new JsonArray();
		for (Element list : AdtXml.elements(content, outer)) {
			for (Element item : AdtXml.elements(list, inner)) {
				JsonObject o = new JsonObject();
				fields.forEach(f -> o.addProperty(f, first(item, f)));
				out.add(o);
			}
			break;
		}
		return out;
	}

	/** The read of an API package or assignment, as JSON a write takes back. */
	static String read(AdtClient c, String type, String name, CancelToken cancel) throws IOException {
		String metadata = get(c, uri(type, name), BLUES_V1, type, name, cancel);
		Document d = AdtXml.parse(metadata);
		JsonObject o = new JsonObject();
		o.addProperty("name", root(d, type));
		o.addProperty("description", AdtXml.attr(d.getDocumentElement(), "description"));
		o.addProperty("package", AdtClient.parsePackage(metadata));
		Element content = content(d);
		if (type.equals("SOD1")) {
			for (String f : List.of("abbreviation", "alias", "namespace", "type")) {
				o.addProperty(f, first(content, f));
			}
			String scope = first(content, "isScopeDependent");
			if (!scope.isEmpty()) {
				o.addProperty("isScopeDependent", scope.equals("true"));
			}
			o.add("tags", list(content, "tags", "tag", List.of("category", "value")));
			o.add("urls", list(content, "urls", "url", URL_FIELDS));
			Document listing = AdtXml.parse(get(c, SOD1 + "/$packageassignments?name="
					+ AdtClient.enc(name.trim().toUpperCase(Locale.ROOT)),
					"application/vnd.sap.adt.oda.packageassignments+xml", type, name, cancel));
			JsonArray assignments = new JsonArray();
			for (Element row : AdtXml.elements(listing, "packageAssignment")) {
				JsonObject a = new JsonObject();
				a.addProperty("name", first(row, "name"));
				a.addProperty("description", first(row, "description"));
				JsonObject api = new JsonObject();
				api.addProperty("type", first(row, "apiWbObjectType"));
				api.addProperty("name", first(row, "apiWbObjectName"));
				if (!first(row, "apiSubWbObjectName").isEmpty()) {
					api.addProperty("subName", first(row, "apiSubWbObjectName"));
				}
				a.add("apiObject", api);
				a.addProperty("isVirtual", first(row, "isVirtual").equals("true"));
				assignments.add(a);
			}
			o.add("assignments", assignments);
		} else {
			o.addProperty("apiPackage", first(content, "packageID"));
			JsonObject api = new JsonObject();
			api.addProperty("type", first(content, "apiWbObjectType"));
			api.addProperty("name", first(content, "apiWbObjectName"));
			for (String[] f : new String[][] { { "subType", "apiSubWbObjectType" }, { "subName", "apiSubWbObjectName" } }) {
				if (!first(content, f[1]).isEmpty()) {
					api.addProperty(f[0], first(content, f[1]));
				}
			}
			o.add("apiObject", api);
			Map<String, String> details = new LinkedHashMap<>();
			for (Element group : AdtXml.elements(d, "apiDetails")) {
				for (Node n = group.getFirstChild(); n != null; n = n.getNextSibling()) {
					if (n instanceof Element e && e.getLocalName() != null && e.getLocalName().startsWith("api")
							&& e.getLocalName().length() > 3) {
						String v = AdtXml.text(e).trim();
						// unused version fields come back as 0000
						if (!v.isEmpty() && !v.equals("0000")) {
							String key = e.getLocalName();
							details.put(Character.toLowerCase(key.charAt(3)) + key.substring(4), v);
						}
					}
				}
				break;
			}
			o.addProperty("apiKind", apiKind(details, first(content, "apiWbObjectType")));
			o.add("apiDetails", Json.GSON.toJsonTree(details));
			if (!first(content, "leadingBusinessObjectType").isEmpty()) {
				o.addProperty("leadingBusinessObjectType", first(content, "leadingBusinessObjectType"));
			}
			o.addProperty("released", first(content, "isReleased").equals("true"));
			if (!first(content, "documentationLink").isEmpty()) {
				o.addProperty("documentationLink", first(content, "documentationLink"));
			}
			o.add("tags", list(content, "tags", "tag", List.of("category", "value")));
		}
		return label(type) + " (" + type + "); change it with adt_write_source, 'source' as this JSON or only the fields "
				+ "to change" + (type.equals("SOD2") ? "; include ord or specs reads its ORD document and resource "
						+ "definitions" : "") + ":\n" + Json.PRETTY.toJson(o);
	}

	private static String apiKind(Map<String, String> d, String objectType) {
		if (d.containsKey("odataV2ServiceName")) {
			return "odata-v2";
		}
		if (d.containsKey("odataV4ServiceName") || d.containsKey("odataV4ServiceGroupName")) {
			return "odata-v4";
		}
		if (d.containsKey("soapServiceName")) {
			return "soap-inbound";
		}
		if (d.containsKey("soapOutboundServiceName")) {
			return "soap-outbound";
		}
		if (d.containsKey("eventName") || d.containsKey("eventRapBusinessObjectName")
				|| d.containsKey("eventRapProducerNamespace")) {
			return "event";
		}
		if (d.containsKey("rfcFunctionModuleName")) {
			return "rfc";
		}
		if (d.containsKey("sqlServiceName")) {
			return "sql";
		}
		return objectType.equals("CLAS") ? "custom" : (objectType.isEmpty() ? "unknown" : objectType.toLowerCase(Locale.ROOT));
	}

	/** One slot of SAP's document wrapper; SAP and Eclipse show an empty one as "null". */
	private static String slot(String body, String wrapper, String name) throws IOException {
		if (body == null || body.isBlank()) {
			return "";
		}
		Document d = AdtXml.parse(body);
		if (d.getDocumentElement() == null || !wrapper.equals(d.getDocumentElement().getLocalName())) {
			throw new AdtException(502, "SAP returned an unexpected document; expected the " + wrapper + " wrapper.");
		}
		List<Element> l = AdtXml.elements(d, name);
		if (l.isEmpty()) {
			return "";
		}
		for (Node n = l.get(0).getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element) {
				throw new AdtException(502, "SAP returned unexpected markup in " + name + ".");
			}
		}
		String v = l.get(0).getTextContent();
		return v.trim().equals("null") ? "" : v;
	}

	private static void htmlPage(String content, String label) throws AdtException {
		String t = content.stripLeading().toLowerCase(Locale.ROOT);
		if (t.startsWith("<!doctype html") || t.startsWith("<html")) {
			throw new AdtException(502, "SAP returned an HTML page in the " + label + " instead of the document; its "
					+ "service may not be active (SICF).");
		}
	}

	private static String documentPath(String file, String name) {
		return SOD2 + "/" + file + "?packageAssignmentId=" + AdtClient.enc(name.trim().toUpperCase(Locale.ROOT));
	}

	/** The ORD document of an assignment; a note when SAP has none. */
	static String ord(AdtClient c, String name, CancelToken cancel) throws IOException {
		String ord = slot(get(c, documentPath("$ordfile", name), "application/vnd.sap.adt.oda.ordfile+xml", "SOD2", name,
				cancel), "ordFile", "ordDocumentFile");
		if (ord.isBlank()) {
			return "SAP has no ORD document for " + name.trim().toUpperCase(Locale.ROOT) + ".";
		}
		htmlPage(ord, "ORD answer");
		try {
			JsonElement e = Json.GSON.fromJson(ord, JsonElement.class);
			if (e != null && e.isJsonObject()) {
				return Json.PRETTY.toJson(e);
			}
		} catch (JsonParseException e) {
			// reported below
		}
		throw new AdtException(502, "SAP returned no valid ORD document (expected a JSON object); it starts with: "
				+ ord.strip().substring(0, Math.min(160, ord.strip().length())));
	}

	/** Kind of a resource definition by its content; never throws. */
	static String kind(String content) {
		String t = content.stripLeading();
		if (t.startsWith("{")) {
			try {
				JsonObject o = Json.GSON.fromJson(t, JsonObject.class);
				for (String[] k : new String[][] { { "openapi", "openapi" }, { "swagger", "openapi" },
						{ "asyncapi", "asyncapi" }, { "sqlapi", "sqlapi" } }) {
					if (o != null && o.has(k[0])) {
						return k[1];
					}
				}
			} catch (RuntimeException e) {
				// unknown
			}
			return "unknown";
		}
		if (t.startsWith("<")) {
			try {
				Element root = AdtXml.parse(t).getDocumentElement();
				String ns = root.getNamespaceURI() == null ? "" : root.getNamespaceURI();
				if ("Edmx".equals(root.getLocalName()) && Set.of("http://docs.oasis-open.org/odata/ns/edmx",
						"http://schemas.microsoft.com/ado/2007/06/edmx").contains(ns)) {
					return "edmx";
				}
				if ("definitions".equals(root.getLocalName()) && ns.equals("http://schemas.xmlsoap.org/wsdl/")) {
					return "wsdl";
				}
				if ("rfcSignature".equals(root.getLocalName()) && ns.equals("http://www.sap.com/aco")) {
					return "rfc";
				}
			} catch (IOException | RuntimeException e) {
				// unknown
			}
		}
		return "unknown";
	}

	/**
	 * The resource definitions of an assignment, one per kind from both tabs of
	 * Eclipse's dialog (the JSON tab wins a tie): with {@code kind} that
	 * document, otherwise a list of what is there.
	 */
	static String specs(AdtClient c, String name, String kind, CancelToken cancel) throws IOException {
		String body = get(c, documentPath("$swaggerfile", name), "application/vnd.sap.adt.oda.swaggerfile+xml", "SOD2",
				name, cancel);
		Map<String, String> byKind = new LinkedHashMap<>();
		List<String> pages = new ArrayList<>();
		for (String[] s : new String[][] { { "jsonFile", "JSON tab" }, { "edmxFile", "EDMX tab" } }) {
			String content = slot(body, "swaggerFile", s[0]);
			if (content.isBlank()) {
				continue;
			}
			try {
				htmlPage(content, s[1]);
			} catch (AdtException e) {
				pages.add(e.getMessage());
				continue;
			}
			byKind.putIfAbsent(kind(content), content);
		}
		String n = name.trim().toUpperCase(Locale.ROOT);
		if (kind == null) {
			if (byKind.isEmpty()) {
				return (pages.isEmpty() ? "SAP has no resource definition for " + n + "." : String.join(" ", pages));
			}
			StringBuilder sb = new StringBuilder("Resource definitions of " + n + " (read one with include ")
					.append(String.join(" or ", byKind.keySet())).append("):\n");
			byKind.forEach((k, v) -> sb.append("- ").append(k).append(", ").append(v.length()).append(" characters\n"));
			pages.forEach(p -> sb.append(p).append('\n'));
			return sb.toString();
		}
		String doc = byKind.get(kind);
		if (doc == null) {
			throw new AdtException(404, "No " + kind + " resource definition for " + n + (byKind.isEmpty() ? ""
					+ (pages.isEmpty() ? "" : ". " + String.join(" ", pages))
					: "; there is " + String.join(", ", byKind.keySet())) + ".");
		}
		return doc;
	}

	// ---- writes ----------------------------------------------------------------

	/** The fields of a write's JSON source; read-only keys are skipped, unknown keys refused. */
	static JsonObject definition(String type, String source, boolean create) throws AdtException {
		JsonElement raw;
		try {
			raw = Json.GSON.fromJson(source == null ? "" : source, JsonElement.class);
		} catch (JsonParseException e) {
			raw = null;
		}
		if (raw == null || !raw.isJsonObject()) {
			throw new AdtException(400, type + " takes 'source' as a JSON object: the read of adt_read_source, or only the "
					+ "fields to change.");
		}
		JsonObject out = new JsonObject();
		for (Map.Entry<String, JsonElement> e : raw.getAsJsonObject().entrySet()) {
			String key = e.getKey();
			JsonElement v = e.getValue();
			if (READ_ONLY.get(type).contains(key)
					|| !create && type.equals("SOD2") && List.of("apiPackage", "apiObject").contains(key)) {
				continue;
			}
			if (!WRITABLE.get(type).contains(key)) {
				throw new AdtException(400, "Unknown " + type + " field '" + key + "'. Writable fields: "
						+ String.join(", ", WRITABLE.get(type)) + ".");
			}
			switch (key) {
			case "isScopeDependent" -> {
				if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) {
					throw new AdtException(400, "'isScopeDependent' is true or false.");
				}
			}
			case "tags" -> checkList(key, v, List.of("category", "value"));
			case "urls" -> checkList(key, v, URL_FIELDS);
			case "apiObject" -> checkObject(key, v, List.of("type", "name", "subType", "subName"));
			default -> {
				if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) {
					throw new AdtException(400, "'" + key + "' is a string.");
				}
			}
			}
			out.add(key, v);
		}
		return out;
	}

	private static void checkList(String key, JsonElement v, List<String> fields) throws AdtException {
		if (!v.isJsonArray()) {
			throw new AdtException(400, "'" + key + "' is an array; it replaces the whole list.");
		}
		for (JsonElement item : v.getAsJsonArray()) {
			checkObject(key, item, fields);
		}
	}

	private static void checkObject(String key, JsonElement v, List<String> fields) throws AdtException {
		if (!v.isJsonObject()) {
			throw new AdtException(400, "Each entry of '" + key + "' is an object with " + String.join(", ", fields) + ".");
		}
		for (Map.Entry<String, JsonElement> f : v.getAsJsonObject().entrySet()) {
			if (!fields.contains(f.getKey())) {
				throw new AdtException(400, "Unknown field '" + f.getKey() + "' in '" + key + "'.");
			}
			if (!f.getValue().isJsonPrimitive() || !f.getValue().getAsJsonPrimitive().isString()) {
				throw new AdtException(400, "'" + key + "." + f.getKey() + "' is a string.");
			}
		}
	}

	private static String str(JsonObject o, String key) {
		JsonElement e = o == null ? null : o.get(key);
		return e == null || e.isJsonNull() ? "" : e.getAsString();
	}

	/** The create document, as Eclipse posts it. */
	static String createXml(String type, String name, String pkg, String description, JsonObject def)
			throws AdtException {
		String p = type.toLowerCase(Locale.ROOT);
		String content;
		if (type.equals("SOD1")) {
			if (str(def, "abbreviation").isBlank()) {
				throw new AdtException(400, "Creating an API package (SOD1) needs 'abbreviation' in 'source'.");
			}
			content = "<sod1:abbreviation>" + AdtXml.escape(str(def, "abbreviation")) + "</sod1:abbreviation>";
		} else {
			JsonObject api = def.get("apiObject") instanceof JsonObject a ? a : null;
			if (str(def, "apiPackage").isBlank() || str(api, "type").isBlank() || str(api, "name").isBlank()) {
				throw new AdtException(400, "Creating an API package assignment (SOD2) needs 'apiPackage' and 'apiObject' "
						+ "{type, name, subType?, subName?} in 'source'.");
			}
			// the sub-object name is fixed width (service name padded, then version): passed through verbatim
			content = "<sod2:packageID>" + AdtXml.escape(str(def, "apiPackage")) + "</sod2:packageID><sod2:apiWbObjectType>"
					+ AdtXml.escape(str(api, "type")) + "</sod2:apiWbObjectType><sod2:apiWbObjectName>"
					+ AdtXml.escape(str(api, "name")) + "</sod2:apiWbObjectName><sod2:apiSubWbObjectType>"
					+ AdtXml.escape(str(api, "subType")) + "</sod2:apiSubWbObjectType><sod2:apiSubWbObjectName>"
					+ AdtXml.escape(str(api, "subName")) + "</sod2:apiSubWbObjectName>";
		}
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<" + p + ":" + p + " xmlns:" + p + "=\"http://www.sap.com/oda/"
				+ p + "\" xmlns:adtcore=\"" + ADTCORE + "\" adtcore:type=\"" + type + "\" adtcore:name=\""
				+ AdtXml.escape(name.trim().toUpperCase(Locale.ROOT)) + "\" adtcore:description=\""
				+ AdtXml.escape(description == null ? "" : description) + "\">\n  <adtcore:packageRef adtcore:name=\""
				+ AdtXml.escape(pkg) + "\"/>\n  <" + p + ":content>" + content + "</" + p + ":content>\n</" + p + ":" + p
				+ ">";
	}

	/** Whether a create leaves fields for a save after it. */
	static boolean needsSave(String type, JsonObject def) {
		List<String> created = type.equals("SOD1") ? List.of("description", "abbreviation")
				: List.of("description", "apiPackage", "apiObject");
		return def.keySet().stream().anyMatch(k -> !created.contains(k));
	}

	/** The child of that local name in the type's namespace, exactly one or none. */
	private static Element child(Element parent, String local, String ns) throws AdtException {
		Element found = null;
		for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element e && local.equals(e.getLocalName()) && ns.equals(e.getNamespaceURI())) {
				if (found != null) {
					throw new AdtException(502, "SAP's document has two " + local + " elements; nothing was saved.");
				}
				found = e;
			}
		}
		return found;
	}

	private static void setChildren(Document d, Element field, List<String[]> items, String itemName) {
		while (field.getFirstChild() != null) {
			field.removeChild(field.getFirstChild());
		}
		String prefix = field.getPrefix() == null ? "" : field.getPrefix() + ":";
		String ns = field.getNamespaceURI();
		for (String[] item : items) {
			Element it = d.createElementNS(ns, prefix + itemName);
			for (int i = 0; i + 1 < item.length; i += 2) {
				Element e = d.createElementNS(ns, prefix + item[i]);
				e.setTextContent(item[i + 1]);
				it.appendChild(e);
			}
			field.appendChild(it);
		}
	}

	/**
	 * SAP's current document with the definition's fields set; everything
	 * else stays. A field SAP switched off for the API package (Eclipse greys
	 * it out) is refused, because SAP would keep the old value and still
	 * report success.
	 */
	static String apply(String type, String xml, JsonObject def) throws IOException {
		Document d = AdtXml.parse(xml);
		String ns = "http://www.sap.com/oda/" + type.toLowerCase(Locale.ROOT);
		Element root = d.getDocumentElement();
		if (root == null || !type.toLowerCase(Locale.ROOT).equals(root.getLocalName()) || !ns.equals(root.getNamespaceURI())) {
			throw new AdtException(502, "SAP returned no " + type + " document; nothing was saved.");
		}
		Element content = child(root, "content", ns);
		if (content == null) {
			throw new AdtException(502, "SAP's " + type + " document has no content element; nothing was saved.");
		}
		if (type.equals("SOD1")) {
			Map<String, String> switches = Map.of("type", "ui_attribute__type", "isScopeDependent",
					"ui_attribute__is_scope_dependent");
			List<String> blocked = new ArrayList<>();
			for (Element item : AdtXml.elements(d, "adtConfigurationItem")) {
				if (first(item, "isEnabled").equals("false")) {
					switches.forEach((field, id) -> {
						if (first(item, "uiObjectId").equals(id) && def.has(field)
								&& !def.get(field).getAsString().equals(first(content, field))) {
							blocked.add(field);
						}
					});
				}
			}
			if (!blocked.isEmpty()) {
				throw new AdtException(400, "SAP does not allow changing " + String.join(", ", blocked) + " of this API "
						+ "package (switched off for its package, as in Eclipse); SAP would keep the old value. Nothing was "
						+ "saved.");
			}
		}
		for (Map.Entry<String, JsonElement> e : def.entrySet()) {
			String key = e.getKey();
			if (key.equals("description")) {
				root.setAttributeNS(ADTCORE, "adtcore:description", e.getValue().getAsString());
				continue;
			}
			if (List.of("apiPackage", "apiObject").contains(key)) {
				continue; // fixed at creation
			}
			String local = key.equals("documentationLink") ? "documentationLinkReplacement" : key;
			Element field = child(content, local, ns);
			if (field == null) {
				throw new AdtException(502, "SAP's " + type + " document has no " + local + " element; nothing was saved.");
			}
			switch (key) {
			case "tags" -> {
				List<String[]> items = new ArrayList<>();
				for (JsonElement t : e.getValue().getAsJsonArray()) {
					items.add(new String[] { "value", str(t.getAsJsonObject(), "value"), "category",
							str(t.getAsJsonObject(), "category") });
				}
				setChildren(d, field, items, "tag");
			}
			case "urls" -> {
				List<String[]> items = new ArrayList<>();
				for (JsonElement u : e.getValue().getAsJsonArray()) {
					List<String> kv = new ArrayList<>();
					URL_FIELDS.forEach(f -> {
						kv.add(f);
						kv.add(str(u.getAsJsonObject(), f));
					});
					items.add(kv.toArray(String[]::new));
				}
				setChildren(d, field, items, "url");
			}
			default -> field.setTextContent(e.getValue().getAsString());
			}
		}
		try {
			var tf = TransformerFactory.newInstance();
			tf.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
			tf.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
			var t = tf.newTransformer();
			t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
			StringWriter w = new StringWriter();
			t.transform(new DOMSource(d), new StreamResult(w));
			return w.toString();
		} catch (TransformerException | IllegalArgumentException e) {
			throw new AdtException(500, "Could not write the " + type + " document: " + e.getMessage());
		}
	}

	private static String messages(Element e) {
		List<String> out = new ArrayList<>();
		for (Element m : AdtXml.elements(e, "message")) {
			String t = first(m, "text");
			if (!t.isBlank()) {
				out.add(t);
			}
		}
		return String.join(" ", out);
	}

	private static Element single(String body, String root) throws IOException {
		Document d = AdtXml.parse(body);
		if (d.getDocumentElement() == null || !root.equals(d.getDocumentElement().getLocalName())) {
			return null;
		}
		List<Element> objects = new ArrayList<>();
		for (Node n = d.getDocumentElement().getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element e && "object".equals(e.getLocalName())) {
				objects.add(e);
			}
		}
		return objects.size() == 1 ? objects.get(0) : null;
	}

	/**
	 * Deletes through SAP's deletion framework, as Eclipse does. Objects SAP
	 * would delete only together with it (a knowledge transfer document) are
	 * refused: deleting both was seen to keep the assignment (ARC-1).
	 *
	 * @return the transport request used, empty for none
	 */
	static String delete(AdtClient c, String type, String name, String transport, CancelToken cancel) throws IOException {
		String url = uri(type, name);
		String n = name.trim().toUpperCase(Locale.ROOT);
		String ref = "adtcore:uri=\"" + AdtXml.escape(url) + "\"";
		String ns = "xmlns:adtcore=\"" + ADTCORE + "\" xmlns:del=\"http://www.sap.com/adt/deletion\"";
		AdtResponse check = c.exchange(AdtRequest.post("/sap/bc/adt/deletion/check",
				"application/vnd.sap.adt.deletion.check.response.v1+xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
						+ "<del:checkRequest " + ns + "><del:object " + ref + "/></del:checkRequest>",
				"application/vnd.sap.adt.deletion.check.request.v1+xml"), cancel);
		if (!check.ok()) {
			throw new AdtException(check.status(), "SAP's deletion check failed: " + AdtErrors.message(check));
		}
		Element checked = single(check.body(), "checkResponse");
		if (checked == null || !url.equals(AdtXml.attr(checked, "uri")) || !"true".equals(AdtXml.attr(checked, "isDeletable"))) {
			String reason = checked == null ? "" : messages(checked);
			throw new AdtException(409, "SAP does not allow deleting " + type + " " + n + (reason.isEmpty() ? "."
					: ": " + reason) + " Nothing was deleted.");
		}
		List<String> included = new ArrayList<>();
		for (Element o : AdtXml.elements(checked, "includedObject")) {
			included.add(AdtXml.attr(o, "type") + " " + AdtXml.attr(o, "name"));
		}
		if (!included.isEmpty()) {
			throw new AdtException(409, type + " " + n + " has objects SAP deletes only together with it: "
					+ String.join(", ", included) + ". Delete them first (a knowledge transfer document with "
					+ "adt_delete_object type SKTD), then " + n + ". Nothing was deleted.");
		}
		String tr = transport == null || transport.isBlank() ? first(checked, "trkorr") : transport.trim().toUpperCase(Locale.ROOT);
		AdtResponse result = c.exchange(AdtRequest.post("/sap/bc/adt/deletion/delete",
				"application/vnd.sap.adt.deletion.response.v1+xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
						+ "<del:deletionRequest " + ns + "><del:object " + ref + ">" + (tr.isEmpty() ? ""
								: "<del:transportNumber>" + AdtXml.escape(tr) + "</del:transportNumber>")
						+ "</del:object></del:deletionRequest>", "application/vnd.sap.adt.deletion.request.v1+xml"),
				cancel);
		if (!result.ok()) {
			throw new AdtException(result.status(), "SAP did not delete " + type + " " + n + ": " + AdtErrors.message(result)
					+ " Check the object before retrying.");
		}
		Element deleted = single(result.body(), "deletionResult");
		String state = deleted == null ? "" : AdtXml.attr(deleted, "isDeleted");
		if (deleted == null || !url.equals(AdtXml.attr(deleted, "uri")) || !List.of("true", "false").contains(state)) {
			throw new AdtException(502, "SAP did not confirm the deletion of " + type + " " + n + "; check the object "
					+ "before retrying.");
		}
		if (state.equals("false")) {
			String reason = messages(deleted);
			throw new AdtException(409, "SAP did not delete " + type + " " + n + (reason.isEmpty() ? "." : ": " + reason));
		}
		return tr;
	}
}
