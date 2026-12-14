package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import com.google.gson.JsonElement;

import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;
import de.kiliantaubmann.bella.core.util.Log;

/**
 * ADT REST calls used by Bella's tools. Pure request building and response
 * parsing; the transport (and thus the logon) comes from the ADT bundle.
 */
public final class AdtClient {

	private final AdtTransport transport;
	private final SourceCache cache;
	private final String cacheScope;
	/** Check variant for ATC runs without one; empty for the system default. */
	private String atcVariant = "";

	public AdtClient(AdtTransport transport) {
		this(transport, null, null);
	}

	/**
	 * @param cache      source cache shared across calls, or {@code null}
	 * @param cacheScope key of the system in the cache (e.g. the destination id)
	 */
	public AdtClient(AdtTransport transport, SourceCache cache, String cacheScope) {
		this.transport = transport;
		this.cache = cache;
		this.cacheScope = cacheScope;
	}

	/**
	 * Sets the check variant ATC runs use when the caller names none, e.g. one
	 * without the remote checks of a central check system.
	 *
	 * @param variant check variant; {@code null} or empty for the system default
	 */
	public AdtClient atcVariant(String variant) {
		this.atcVariant = variant == null ? "" : variant.trim().toUpperCase(Locale.ROOT);
		return this;
	}

	static String enc(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8);
	}

	/** Sends a request through this client's transport and returns the response whatever its status. */
	AdtResponse exchange(AdtRequest r, CancelToken cancel) throws IOException {
		return exchange(transport, r, cancel);
	}

	private AdtResponse send(AdtRequest r, CancelToken cancel) throws IOException {
		AdtResponse response = exchange(transport, r, cancel);
		if (!response.ok()) {
			throw new AdtException(response.status(), AdtErrors.message(response));
		}
		return response;
	}

	private static final Pattern BASE64_CONTENT = Pattern.compile("(<chkrun:content>)([A-Za-z0-9+/=\\s]+)(</chkrun:content>)");

	/**
	 * A request body for the log without the base64 source a syntax check
	 * carries: masking cannot see into it, so names and code would leak.
	 */
	static String withoutBase64(String body) {
		Matcher m = BASE64_CONTENT.matcher(body);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			m.appendReplacement(sb, Matcher.quoteReplacement(
					m.group(1) + "[source, " + m.group(2).length() + " characters base64]" + m.group(3)));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	/**
	 * Refuses a path with a dot segment ({@code .} or {@code ..}, also
	 * percent-encoded): a name or id that became one would address another
	 * resource than the request means (as ARC-1's HTTP layer refuses them).
	 */
	static void refuseDotSegments(String path) throws AdtException {
		int q = path.indexOf('?');
		for (String segment : (q < 0 ? path : path.substring(0, q)).split("/", -1)) {
			String s = segment.replaceAll("(?i)%2e", ".");
			if (s.equals(".") || s.equals("..")) {
				throw new AdtException(400, "Refused a request path with a dot segment: " + path);
			}
		}
	}

	/** Sends a request and writes method, path, status and duration to Bella's log. */
	static AdtResponse exchange(AdtTransport t, AdtRequest r, CancelToken cancel) throws IOException {
		refuseDotSegments(r.path());
		long start = System.nanoTime();
		String what = (t.isStateful() ? "[stateful] " : "") + r.method() + " " + r.path();
		Log.debug(AREA, () -> r.body() == null ? what : what + " body:\n" + Log.clip(withoutBase64(r.body()), 4_000));
		AdtResponse response;
		try {
			response = t.send(r, cancel);
		} catch (IOException | RuntimeException e) {
			Log.warn(AREA, what + " failed after " + Log.millisSince(start) + " ms: " + e);
			throw e;
		}
		if (response.ok() || response.status() == 304) {
			// 304: the cached source is still current
			Log.info(AREA, what + " -> " + response.status() + " (" + Log.millisSince(start) + " ms)");
		} else {
			Log.warn(AREA, what + " -> " + response.status() + " (" + Log.millisSince(start) + " ms): "
					+ AdtErrors.message(response));
			Log.debug(AREA, () -> "response body:\n" + Log.clip(response.body(), 4_000));
		}
		return response;
	}

	private static final String AREA = "adt";

	private AdtResponse sendLegacyAware(AdtRequest r, CancelToken cancel) throws IOException {
		AdtResponse response = exchangeLegacyAware(transport, r, cancel);
		if (!response.ok()) {
			throw new AdtException(response.status(), AdtErrors.message(response));
		}
		return response;
	}

	/**
	 * {@link #exchange}, repeated once with SAP's unversioned media type when
	 * an old release (7.40) has no handler for the wildcard one and answers
	 * 400 ExceptionContentHandlerNotFound: class metadata and the create POST
	 * of classes and programs (as in ARC-1 #907). Not a default, since 7.58
	 * rejects unversioned types.
	 */
	static AdtResponse exchangeLegacyAware(AdtTransport t, AdtRequest r, CancelToken cancel) throws IOException {
		AdtResponse response = exchange(t, r, cancel);
		AdtRequest retry = legacyMediaTypeRetry(r, response);
		return retry == null ? response : exchange(t, retry, cancel);
	}

	static AdtRequest legacyMediaTypeRetry(AdtRequest r, AdtResponse response) {
		if (response.status() != 400 || response.body() == null
				|| !response.body().contains("ExceptionContentHandlerNotFound")) {
			return null;
		}
		String key = r.path().replaceFirst("[?#].*", "");
		if (r.method().equals("GET") && "application/*".equals(r.headers().get("Accept"))
				&& key.matches("/sap/bc/adt/oo/classes/[^/]+")) {
			return r.withHeader("Accept", "application/vnd.sap.adt.oo.classes+xml");
		}
		if (r.method().equals("POST") && "application/*".equals(r.contentType())) {
			String type = switch (key) {
			case "/sap/bc/adt/oo/classes" -> "application/vnd.sap.adt.oo.classes+xml";
			case "/sap/bc/adt/programs/programs" -> "application/vnd.sap.adt.programs.programs+xml";
			default -> null;
			};
			if (type != null) {
				return new AdtRequest(r.method(), r.path(), r.headers(), r.body(), type);
			}
		}
		return null;
	}

	// ---- search ----------------------------------------------------------

	public List<AdtObjectRef> search(String query, String type, int max, CancelToken cancel) throws IOException {
		return search(query, type, null, max, cancel);
	}

	/** @param pkg only objects of this package, or {@code null} */
	public List<AdtObjectRef> search(String query, String type, String pkg, int max, CancelToken cancel)
			throws IOException {
		StringBuilder path = new StringBuilder("/sap/bc/adt/repository/informationsystem/search?operation=quickSearch&query=")
				.append(enc(query)).append("&maxResults=").append(max);
		if (type != null && !type.isBlank()) {
			path.append("&objectType=").append(enc(type.toUpperCase(Locale.ROOT)));
		}
		if (pkg != null && !pkg.isBlank()) {
			path.append("&packageName=").append(enc(pkg.trim().toUpperCase(Locale.ROOT)));
		}
		AdtResponse r = send(AdtRequest.get(path.toString(), "application/xml"), cancel);
		return inPackage(parseObjectReferences(r.body()), pkg);
	}

	/**
	 * Only the objects of {@code pkg} ({@code null}: all). The quick search
	 * also lists objects of subpackages, and releases that do not know the
	 * packageName filter ignore it and return objects of any package (ARC-1
	 * #999). Subpackages themselves stay: their package is {@code pkg}. Once
	 * other packages show up, objects without a package are dropped as well.
	 */
	static List<AdtObjectRef> inPackage(List<AdtObjectRef> refs, String pkg) {
		if (pkg == null || pkg.isBlank()) {
			return refs;
		}
		String p = pkg.trim();
		boolean ignored = refs.stream().anyMatch(r -> !r.packageName().isBlank() && !r.packageName().equalsIgnoreCase(p));
		return refs.stream().filter(r -> r.packageName().equalsIgnoreCase(p) || !ignored && r.packageName().isBlank())
				.toList();
	}

	/** One object with lines that contain the searched text. */
	public record SourceHit(String name, String type, String uri, List<SourceLine> lines) {
	}

	/** A matching line, counted from 1 (0 if ADT does not say). */
	public record SourceLine(int line, String text) {
	}

	/**
	 * Full-text search in ABAP sources (ADT's text search, SAP_BASIS 7.51 and later; the request follows ARC-1).
	 *
	 * @param type    object type filter, e.g. CLAS, or {@code null}
	 * @param pkg     package filter, or {@code null}
	 */
	public List<SourceHit> searchSource(String text, String type, String pkg, int max, CancelToken cancel)
			throws IOException {
		StringBuilder path = new StringBuilder("/sap/bc/adt/repository/informationsystem/textsearch?searchString=")
				.append(enc(text)).append("&searchFromIndex=1&searchToIndex=").append(max);
		if (type != null && !type.isBlank()) {
			String t = type.trim().toUpperCase(Locale.ROOT);
			// the filter takes the short form; function modules are FUNC, not FUGR/FF
			path.append("&objectType=").append(enc(t.equals("FUGR/FF") ? "FUNC" : t.replaceFirst("/.*", "")));
		}
		if (pkg != null && !pkg.isBlank()) {
			path.append("&packageName=").append(enc(pkg.trim().toUpperCase(Locale.ROOT)));
		}
		AdtResponse r = exchange(transport, AdtRequest.get(path.toString(), "application/xml"), cancel);
		if (!r.ok()) {
			throw new AdtException(r.status(), textSearchError(r));
		}
		return parseSourceHits(r.body());
	}

	private static String textSearchError(AdtResponse r) {
		String msg = AdtErrors.message(r);
		String body = r.body() == null ? "" : r.body();
		// the message itself, not the whole body: a body may mention "020" anywhere, e.g. in a date
		if (UNSUPPORTED_ID.matcher(body).find() && UNSUPPORTED_NO.matcher(body).find()
				|| msg.toLowerCase(Locale.ROOT).contains("not supported")) {
			return "This SAP system does not support source code search (SADT_REST 020).";
		}
		return switch (r.status()) {
		case 401, 403 -> "No authorization for source code search (authorization object S_ADT_RES): " + msg;
		case 404 -> "This SAP system has no source code search (ADT text search is missing).";
		case 501 -> "Source code search needs SAP_BASIS 7.51 or later.";
		default -> "Source code search failed: " + msg;
		};
	}

	/** T100 key SADT_REST 020 in an ADT exception: the system has no text search. */
	private static final Pattern UNSUPPORTED_ID = Pattern.compile("T100KEY-ID\"[^>]*>\\s*SADT_REST\\s*<");
	private static final Pattern UNSUPPORTED_NO = Pattern.compile("T100KEY-NO\"[^>]*>\\s*0*20\\s*<");
	private static final Pattern START_LINE = Pattern.compile("#start=(\\d+)|\\bposition:(\\d+)");
	private static final Pattern OBJECT_NAME = Pattern.compile("(?i)objectName:([^,#]+)");

	static List<SourceHit> parseSourceHits(String xml) throws IOException {
		List<SourceHit> out = new ArrayList<>();
		Document d = AdtXml.parse(xml);
		List<Element> objects = AdtXml.elements(d, "textSearchObject");
		for (Element o : objects) {
			List<SourceLine> lines = new ArrayList<>();
			for (Element l : AdtXml.elements(o, "textLine")) {
				// nested objects (a class and its include) list their own lines; count each line once
				if (nearestSearchObject(l) != o) {
					continue;
				}
				String content = "";
				for (Element c : AdtXml.elements(l, "content")) {
					content = AdtXml.text(c);
					break;
				}
				lines.add(new SourceLine(lineOfUri(AdtXml.attr(l, "uri")), snippet(content)));
			}
			// parent nodes only give the path to the hits
			if (lines.isEmpty()) {
				continue;
			}
			String uri = AdtXml.attr(o, "uri");
			String name = objectNameOfUri(uri);
			String type = "";
			for (Element m : AdtXml.elements(o, "adtMainObject")) {
				type = AdtXml.attr(m, "type");
				name = name.isEmpty() ? AdtXml.attr(m, "name") : name;
				break;
			}
			out.add(new SourceHit(name, type, uri, lines));
		}
		if (!objects.isEmpty()) {
			return out;
		}
		// older releases answer with object references
		for (Element r : AdtXml.elements(d, "objectReference")) {
			List<SourceLine> lines = new ArrayList<>();
			for (Element m : AdtXml.elements(r, "textSearchResult")) {
				String line = AdtXml.attr(m, "line");
				String snip = AdtXml.attr(m, "snippet");
				lines.add(new SourceLine(line.matches("\\d+") ? Integer.parseInt(line) : 0,
						snippet(snip.isEmpty() ? AdtXml.text(m) : snip)));
			}
			out.add(new SourceHit(AdtXml.attr(r, "name"), AdtXml.attr(r, "type"), AdtXml.attr(r, "uri"), lines));
		}
		return out;
	}

	private static Element nearestSearchObject(Element e) {
		for (Node n = e.getParentNode(); n != null; n = n.getParentNode()) {
			if (n instanceof Element p && "textSearchObject".equals(p.getLocalName())) {
				return p;
			}
		}
		return null;
	}

	private static String decode(String s) {
		try {
			return java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return s;
		}
	}

	private static int lineOfUri(String uri) {
		Matcher m = START_LINE.matcher(decode(uri));
		return m.find() ? Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2)) : 0;
	}

	/** The object name inside a proxy URI ({@code …?content=objectName:ZCL_X,…}). */
	private static String objectNameOfUri(String uri) {
		int i = uri.indexOf("content=");
		if (i < 0) {
			return "";
		}
		String content = decode(uri.substring(i + 8).replaceFirst("&.*", ""));
		Matcher m = OBJECT_NAME.matcher(content);
		String raw = m.find() ? m.group(1) : content.split("#")[0];
		return raw.replaceFirst("=+.*$", "").trim();
	}

	private static String snippet(String raw) {
		return raw.replaceAll("(?i)</?b>", "").replaceAll("\\s+", " ").trim();
	}

	/** Objects of a package (search by package name; nodestructure mixes up descriptions on real systems). */
	public List<AdtObjectRef> packageContents(String packageName, int max, CancelToken cancel) throws IOException {
		String path = "/sap/bc/adt/repository/informationsystem/search?operation=quickSearch&query=*&packageName="
				+ enc(packageName.trim().toUpperCase(Locale.ROOT)) + "&maxResults=" + max;
		return parseObjectReferences(send(AdtRequest.get(path, "application/xml"), cancel).body());
	}

	static List<AdtObjectRef> parseObjectReferences(String xml) throws IOException {
		List<AdtObjectRef> refs = new ArrayList<>();
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "objectReference")) {
			refs.add(new AdtObjectRef(AdtXml.attr(e, "uri"), AdtXml.attr(e, "name"), AdtXml.attr(e, "type"),
					AdtXml.attr(e, "packageName"), AdtXml.attr(e, "description")));
		}
		return refs;
	}

	/**
	 * Resolves an object to its ADT URI: directly from the type when possible,
	 * otherwise via an exact-name search.
	 */
	public AdtObjectRef resolve(String name, String type, CancelToken cancel) throws IOException {
		type = searchType(type);
		if (TEXT_POOL.equals(type)) {
			// no repository search knows REPT; the pool sits on the textelements service of its owner
			String[] owner = textPoolOwner(name);
			return new AdtObjectRef(textElementsUri(owner[0], owner[1]), owner[1], TEXT_POOL, "", "");
		}
		String direct = AdtObjectRef.uriFor(name, type);
		if (direct != null) {
			return new AdtObjectRef(direct, name.toUpperCase(Locale.ROOT), type, "", "");
		}
		for (AdtObjectRef ref : search(name, type, 20, cancel)) {
			if (ref.name().equalsIgnoreCase(name)) {
				return ref;
			}
		}
		throw new AdtException(404, "Object not found: " + name + (type == null ? "" : " (" + type + ")"));
	}

	/** Maps names models commonly use to ADT search types, e.g. {@code FUNC} to {@code FUGR/FF}. */
	static String searchType(String type) {
		if (type == null || type.isBlank()) {
			return null;
		}
		String t = type.trim().toUpperCase(Locale.ROOT);
		return switch (t) {
		case "FUNC", "FUNCTION", "FM", "FUNCTION_MODULE" -> "FUGR/FF";
		case "TABLE" -> "TABL/DT";
		case "STRUCTURE", "STRU" -> "TABL/DS";
		case "DATA_ELEMENT" -> "DTEL";
		case "DOMAIN" -> "DOMA";
		case "TABLE_TYPE" -> "TTYP";
		case "CLASS" -> "CLAS";
		case "INTERFACE" -> "INTF";
		case "PROGRAM", "REPORT" -> "PROG";
		case "REPT", "TEXTPOOL", "TEXT_POOL", "TEXT_ELEMENTS", "TEXTELEMENTS" -> TEXT_POOL;
		case "CDS" -> "DDLS";
		case "TRANSACTION", "TCODE" -> "TRAN";
		case "LOCK_OBJECT", "LOCKOBJECT" -> "ENQU";
		case "KTD", "KNOWLEDGE_TRANSFER_DOCUMENT" -> "SKTD";
		case "ENHANCEMENT", "ENHANCEMENT_IMPLEMENTATION", "BADI_IMPLEMENTATION" -> "ENHO";
		case "ENHANCEMENT_SPOT", "BADI_SPOT" -> "ENHS";
		case "TECHNICAL_SETTINGS" -> "TABL/DTT";
		case "AUTHORIZATION_FIELD" -> "AUTH";
		case "TOGGLE", "FEATURETOGGLE" -> "FEATURE_TOGGLE";
		case "DDIC_VIEW" -> "VIEW";
		default -> t;
		};
	}

	// ---- source ------------------------------------------------------------

	public String readSource(String objectUri, String include, CancelToken cancel) throws IOException {
		return readSource(objectUri, include, null, cancel);
	}

	/**
	 * Source text of an object or class include.
	 *
	 * @param version {@code active}, {@code inactive} or {@code null} for what
	 *                ADT returns by default (the inactive version if there is one)
	 */
	public String readSource(String objectUri, String include, String version, CancelToken cancel) throws IOException {
		String path = AdtObjectRef.sourceUri(objectUri, include);
		if (version != null && !version.isBlank()) {
			path += "?version=" + enc(version.toLowerCase(Locale.ROOT));
		}
		AdtRequest request = AdtRequest.get(path, "text/plain");
		SourceCache.Entry cached = cache == null ? null : cache.get(cacheScope, path);
		if (cached != null) {
			request = request.withHeader("If-None-Match", cached.etag());
		}
		AdtResponse r = exchange(transport, request, cancel);
		if (r.status() == 304 && cached != null) {
			return cached.text();
		}
		if (r.status() == 404 && (version == null || version.isBlank()) && include != null && !include.isBlank()
				&& !include.equalsIgnoreCase("main")) {
			// SAP answers a missing local include with "does not have any inactive version"; with an
			// explicit version that message is literal, so only the default read is translated
			throw new AdtException(404, missingIncludeMessage(include) + " (SAP: " + AdtErrors.message(r) + ")");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		String etag = r.header("ETag");
		if (cache != null && etag != null && !etag.isBlank()) {
			cache.put(cacheScope, path, etag, r.body());
		}
		return r.body();
	}

	static String missingIncludeMessage(String include) {
		String inc = include.toLowerCase(Locale.ROOT);
		String reason = switch (inc) {
		case "testclasses" -> "the class has no local test classes";
		case "definitions" -> "the class has no local type definitions";
		case "implementations" -> "the class has no local class implementations";
		case "macros" -> "the class has no macros";
		default -> "the object has no such include";
		};
		return "Include " + inc + " not found: " + reason + ", or the " + (reason.startsWith("the class") ? "class"
				: "object") + " itself does not exist";
	}

	/** Drops cached sources of an object after it was written or activated. */
	public void invalidate(String objectUri) {
		if (cache != null) {
			cache.invalidate(cacheScope, objectUri);
		}
	}

	/**
	 * Names (upper case) of the objects with changes that are saved but not
	 * activated, from the developer's inactive-objects list. Empty when the
	 * system does not offer the list.
	 */
	public List<String> inactiveObjects(CancelToken cancel) throws IOException {
		AdtResponse r = exchange(transport, AdtRequest.get("/sap/bc/adt/activation/inactiveobjects",
				"application/vnd.sap.adt.inactivectsobjects.v1+xml, application/xml;q=0.8"), cancel);
		if (!r.ok()) {
			return List.of();
		}
		return parseInactiveObjects(r.body());
	}

	static List<String> parseInactiveObjects(String xml) throws IOException {
		List<String> out = new ArrayList<>();
		if (xml == null || xml.isBlank()) {
			return out;
		}
		Document doc = AdtXml.parse(xml);
		// ioc:ref on newer releases, a flat list of objectReference on 7.50
		List<Element> refs = new ArrayList<>(AdtXml.elements(doc, "ref"));
		refs.addAll(AdtXml.elements(doc, "objectReference"));
		for (Element e : refs) {
			String name = AdtXml.attr(e, "name").toUpperCase(Locale.ROOT);
			if (AdtXml.attr(e, "uri").contains("/cts/")) {
				continue; // the transport request an object is recorded in
			}
			if (!name.isEmpty() && !out.contains(name)) {
				out.add(name);
			}
		}
		return out;
	}

	/** Main types ADT describes only as XML, without a source text. */
	private static final List<String> XML_ONLY = List.of("DTEL", "DOMA", "TTYP", "MSAG", "VIEW", "SHLP", "ENQU",
			"TRAN", "SKTD", "AUTH", "FEATURE_TOGGLE", "FTG2");

	/** Characters of an XML description kept by {@link #readDefinition}. */
	static final int XML_SUMMARY_CHARS = 8_000;

	static boolean xmlOnly(String type) {
		if (type == null) {
			return false;
		}
		String t = type.toUpperCase(Locale.ROOT);
		int slash = t.indexOf('/');
		return t.equals("TABL/DTT") || XML_ONLY.contains(slash > 0 ? t.substring(0, slash) : t);
	}

	/**
	 * Source or definition of any repository object: the source text where ADT
	 * has one (classes, programs, CDS, function modules and, on newer releases,
	 * tables and structures), otherwise a compact summary of the object's XML
	 * description (data elements, domains, table types, message classes, …).
	 */
	public String readDefinition(AdtObjectRef ref, CancelToken cancel) throws IOException {
		String uri = AdtObjectRef.objectUri(ref.uri());
		if (ref.type() != null && ref.type().toUpperCase(Locale.ROOT).startsWith("SKTD")) {
			return knowledgeTransferDocument(ref, uri, cancel);
		}
		if (uri.startsWith(AdtBadi.COLLECTION + "/")) {
			String described = AdtBadi.describe(AdtBadi.parse(readMetadata(uri, AdtBadi.ENHO_TYPE, cancel)));
			if (described != null) {
				return described;
			}
		}
		if (uri.startsWith(AdtSpecialObjects.AUTH)) {
			return AdtSpecialObjects.describeAuth(readMetadata(uri, AdtSpecialObjects.AUTH_TYPE, cancel));
		}
		if (uri.startsWith(AdtSpecialObjects.TOGGLES)) {
			return AdtSpecialObjects.describeToggle(readMetadata(uri + "/states", AdtSpecialObjects.TOGGLE_TYPE, cancel),
					ref.name());
		}
		AdtServerDriven.Type sdo = AdtServerDriven.ofUri(uri);
		if (sdo != null) {
			// an unversioned read of an index can hide another user's pending change (ARC-1)
			String version = sdo.code().equals("TABL/DTI") ? "?version=inactive" : "";
			String meta;
			try {
				meta = readMetadata(uri + version, sdo.metadataType(), cancel);
			} catch (AdtException e) {
				if (e.status() == 404) {
					throw new AdtException(404, "No " + sdo.code() + " " + ref.name() + ". If the name is right: "
							+ AdtServerDriven.unavailable(sdo));
				}
				throw e;
			}
			String src = send(AdtRequest.get(uri + "/source/main" + version, "application/json, text/plain, */*"), cancel)
					.body();
			if (sdo.json()) {
				try {
					src = Json.PRETTY.toJson(Json.GSON.fromJson(src, JsonElement.class));
				} catch (RuntimeException notJson) {
					// shown as SAP sent it
				}
			}
			return AdtServerDriven.header(sdo, meta) + "\n" + src;
		}
		if (uri.startsWith(AdtLockObject.COLLECTION + "/")) {
			return AdtLockObject.describe(AdtLockObject.parse(readMetadata(uri, AdtLockObject.TYPE, cancel)));
		}
		if (uri.startsWith(AdtTableSettings.COLLECTION + "/")) {
			String table = ref.name();
			try {
				return AdtTableSettings.describe(AdtTableSettings.parse(readMetadata(AdtTableSettings.readUri(table),
						AdtTableSettings.TYPE, cancel)));
			} catch (AdtException e) {
				if (e.status() == 404 || e.status() == 406) {
					throw new AdtException(e.status(), "No technical settings of " + table + " through ADT: either "
							+ "there is no such table, or the system has no ADT service for them (7.50 has none).");
				}
				throw e;
			}
		}
		if (uri.startsWith("/sap/bc/adt/enhancements/enhsxsb/")) {
			return AdtBadi.describe(AdtBadi.parseSpot(readMetadata(uri, AdtBadi.SPOT_TYPE, cancel)));
		}
		if (!xmlOnly(ref.type())) {
			try {
				return readSource(uri, null, cancel);
			} catch (AdtException e) {
				if (!isMissingEndpoint(e)) {
					throw e;
				}
			}
		}
		try {
			AdtResponse r = send(AdtRequest.get(uri, "application/*"), cancel);
			return AdtXml.summarize(r.body(), XML_SUMMARY_CHARS);
		} catch (AdtException e) {
			if (!isMissingEndpoint(e)) {
				throw e;
			}
			throw new AdtException(e.status(), "The definition of " + ref.name() + " (" + ref.type()
					+ ") cannot be read through ADT on this SAP release. ARC-1 may be able to read it.");
		}
	}

	/**
	 * A knowledge transfer document as Markdown: ADT wraps the text of each
	 * documented element base64 encoded in {@code <sktd:text>}.
	 */
	private String knowledgeTransferDocument(AdtObjectRef ref, String uri, CancelToken cancel) throws IOException {
		AdtResponse r = exchange(transport, AdtRequest.get(uri, "application/vnd.sap.adt.sktdv2+xml, application/xml;q=0.8"),
				cancel);
		if (r.status() == 404) {
			throw new AdtException(404, "No knowledge transfer document (SKTD) " + ref.name() + ". They are optional "
					+ "documentation of an object; this one has none, or the name is wrong.");
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return ktdText(r.body());
	}

	static String ktdText(String xml) throws IOException {
		Document doc = AdtXml.parse(xml);
		StringBuilder sb = new StringBuilder();
		List<Element> elements = AdtXml.elements(doc, "element");
		for (Element e : elements.isEmpty() ? List.of(doc.getDocumentElement()) : elements) {
			List<Element> texts = AdtXml.elements(e, "text");
			if (texts.isEmpty()) {
				continue;
			}
			String encoded = AdtXml.text(texts.get(0)).replaceAll("\\s+", "");
			if (encoded.isEmpty()) {
				continue;
			}
			String text;
			try {
				text = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
			} catch (IllegalArgumentException notBase64) {
				text = AdtXml.text(texts.get(0));
			}
			List<Element> ids = AdtXml.elements(e, "id");
			String id = ids.isEmpty() ? "" : AdtXml.text(ids.get(0)).trim();
			if (elements.size() > 1 && !id.isEmpty()) {
				sb.append("## ").append(id).append("\n\n");
			}
			sb.append(text.strip()).append("\n\n");
		}
		return sb.isEmpty() ? "(The document has no text.)" : sb.toString().strip();
	}

	private static boolean isMissingEndpoint(AdtException e) {
		return e.status() == 404 || e.status() == 406 || e.status() == 415 || e.status() == 405;
	}

	/**
	 * Package of an object from its ADT description (upper case), or empty if
	 * the description names none. Function modules take their group's package.
	 */
	public String packageOf(String objectUri, CancelToken cancel) throws IOException {
		String uri = AdtObjectRef.objectUri(objectUri);
		String pkg = parsePackage(sendLegacyAware(AdtRequest.get(uri, "application/*"), cancel).body());
		int fm = uri.indexOf("/fmodules/");
		if (pkg.isEmpty() && fm > 0) {
			pkg = parsePackage(send(AdtRequest.get(uri.substring(0, fm), "application/*"), cancel).body());
		}
		return pkg;
	}

	static String parsePackage(String xml) throws IOException {
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "packageRef")) {
			String name = AdtXml.attr(e, "name");
			if (!name.isEmpty()) {
				return name.toUpperCase(Locale.ROOT);
			}
		}
		return "";
	}

	// ---- system, transports, dumps -------------------------------------------

	/** Release and kind of a system, from its installed software components. */
	public record SystemInfo(String basisRelease, boolean cloud) {

		/** Release and cloud flag for Bella's style check. */
		public de.kiliantaubmann.bella.core.lint.AbapLint.Target lintTarget() {
			return de.kiliantaubmann.bella.core.lint.AbapLint.Target.of(basisRelease, cloud);
		}

		/** e.g. "SAP_BASIS 758, on-premise" or "SAP BTP ABAP Environment (ABAP Cloud only)". */
		public String describe() {
			if (cloud) {
				return "SAP BTP ABAP Environment (ABAP Cloud only, released APIs)";
			}
			return basisRelease.isEmpty() ? "on-premise, release unknown" : "SAP_BASIS " + basisRelease + ", on-premise";
		}
	}

	public SystemInfo systemInfo(CancelToken cancel) throws IOException {
		return parseComponents(send(AdtRequest.get("/sap/bc/adt/system/components", "application/atom+xml;type=feed"),
				cancel).body());
	}

	static SystemInfo parseComponents(String xml) throws IOException {
		String basis = "";
		boolean cloud = false;
		for (Element entry : AdtXml.elements(AdtXml.parse(xml), "entry")) {
			List<Element> ids = AdtXml.elements(entry, "id");
			List<Element> titles = AdtXml.elements(entry, "title");
			String id = ids.isEmpty() ? "" : AdtXml.text(ids.get(0)).trim().toUpperCase(Locale.ROOT);
			String title = titles.isEmpty() ? "" : AdtXml.text(titles.get(0));
			if (id.equals("SAP_BASIS")) {
				basis = title.split(";")[0].trim();
			} else if (id.equals("SAP_CLOUD")) {
				cloud = true;
			}
		}
		return new SystemInfo(basis, cloud);
	}

	/** Result of SAP's transport check for changing an object. */
	public record TransportCheck(String packageName, boolean local, boolean recordingRequired, String lockedIn,
			List<String> candidates, List<String> errors) {
	}

	/**
	 * Asks SAP which transport request a change of the object needs: whether it
	 * is recorded at all, the request it is already locked in and the
	 * developer's open requests that fit.
	 *
	 * @param operation {@code I} for creating the object, empty for changing it
	 */
	public TransportCheck transportCheck(String objectUri, String packageName, String operation, CancelToken cancel)
			throws IOException {
		String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><asx:abap xmlns:asx=\"http://www.sap.com/abapxml\" version=\"1.0\">"
				+ "<asx:values><DATA><DEVCLASS>" + AdtXml.escape(packageName) + "</DEVCLASS><URI>"
				+ AdtXml.escape(AdtObjectRef.objectUri(objectUri)) + "</URI><OPERATION>" + AdtXml.escape(operation)
				+ "</OPERATION></DATA></asx:values></asx:abap>";
		AdtResponse r = send(AdtRequest.post("/sap/bc/adt/cts/transportchecks", "application/vnd.sap.as+xml", body,
				"application/vnd.sap.as+xml;charset=UTF-8;dataname=com.sap.adt.transport.service.checkData"), cancel);
		return parseTransportCheck(r.body());
	}

	static TransportCheck parseTransportCheck(String xml) throws IOException {
		Document doc = AdtXml.parse(xml);
		String pkg = first(doc, "DEVCLASS");
		boolean local = first(doc, "DLVUNIT").equals("LOCAL") || pkg.startsWith("$");
		boolean recording = first(doc, "RECORDING").equals("X") || first(doc, "KORRFLAG").equals("X");
		String locked = "";
		for (Element locks : AdtXml.elements(doc, "LOCKS")) {
			for (Element h : AdtXml.elements(locks, "TRKORR")) {
				locked = AdtXml.text(h).trim();
				break;
			}
		}
		List<String> candidates = new ArrayList<>();
		for (Element requests : AdtXml.elements(doc, "REQUESTS")) {
			for (Element header : AdtXml.elements(requests, "REQ_HEADER")) {
				String id = first(header, "TRKORR");
				if (!id.isEmpty() && !candidates.stream().anyMatch(c -> c.startsWith(id + " "))) {
					candidates.add(id + " " + first(header, "AS4TEXT") + " (" + first(header, "AS4USER") + ")");
				}
			}
		}
		List<String> errors = new ArrayList<>();
		for (Element m : AdtXml.elements(doc, "CTS_MESSAGE")) {
			String sev = first(m, "SEVERITY").toUpperCase(Locale.ROOT);
			if (sev.equals("E") || sev.equals("A") || sev.equals("X")) {
				errors.add(first(m, "TEXT"));
			}
		}
		return new TransportCheck(pkg, local, recording, locked, candidates, errors);
	}

	private static String first(Node root, String localName) {
		List<Element> e = AdtXml.elements(root, localName);
		return e.isEmpty() ? "" : AdtXml.text(e.get(0)).trim();
	}

	/** One short dump (ST22). */
	public record Dump(String id, String time, String user, String error, String program) {
	}

	/** Newest short dumps, optionally only those of one user. */
	public List<Dump> dumps(String user, int max, CancelToken cancel) throws IOException {
		StringBuilder path = new StringBuilder("/sap/bc/adt/runtime/dumps?$top=").append(max);
		if (user != null && !user.isBlank()) {
			path.append("&$query=").append(enc("and(equals(user," + user.trim().toUpperCase(Locale.ROOT) + "))"));
		}
		return parseDumps(send(AdtRequest.get(path.toString(), "application/atom+xml;type=feed"), cancel).body());
	}

	static List<Dump> parseDumps(String xml) throws IOException {
		List<Dump> out = new ArrayList<>();
		for (Element entry : AdtXml.elements(AdtXml.parse(xml), "entry")) {
			String id = dumpId(entry);
			if (id.isEmpty()) {
				continue;
			}
			String error = "";
			String program = "";
			for (Element c : AdtXml.elements(entry, "category")) {
				String label = AdtXml.attr(c, "label").toLowerCase(Locale.ROOT);
				String term = AdtXml.attr(c, "term");
				if (label.contains("program")) {
					program = term;
				} else if (error.isEmpty()) {
					error = term;
				}
			}
			List<Element> names = AdtXml.elements(entry, "name");
			String published = first(entry, "published");
			out.add(new Dump(id, published.isEmpty() ? first(entry, "updated") : published,
					names.isEmpty() ? "" : AdtXml.text(names.get(0)).trim(), error, program));
		}
		return out;
	}

	private static String dumpId(Element entry) {
		for (Element link : AdtXml.elements(entry, "link")) {
			String href = AdtXml.attr(link, "href");
			int i = href.indexOf("/runtime/dump/");
			if (i >= 0 && "self".equals(AdtXml.attr(link, "rel"))) {
				return href.substring(i + "/runtime/dump/".length());
			}
		}
		String id = first(entry, "id");
		int i = id.indexOf("/runtime/dumps/");
		return i >= 0 ? id.substring(i + "/runtime/dumps/".length()) : "";
	}

	/** Formatted text of a short dump, as ST22 shows it. */
	public String dumpText(String id, CancelToken cancel) throws IOException {
		String raw = id == null ? "" : id.trim().replaceFirst("^.*/runtime/dumps?/", "");
		String segment = AdtDiagnostics.pathSegments(raw, false, "dump id");
		return send(AdtRequest.get("/sap/bc/adt/runtime/dump/" + segment + "/formatted", "text/plain"), cancel).body();
	}

	// ---- transport requests and versions ----------------------------------------

	/**
	 * Transport requests of a user (Workbench, Customizing, transport of copies).
	 *
	 * @param status {@code D} modifiable (default), {@code R} released
	 */
	public List<AdtTransportRequest> transports(String user, String status, CancelToken cancel) throws IOException {
		String st = status == null || status.isBlank() ? "D" : status.trim().toUpperCase(Locale.ROOT);
		String path = "/sap/bc/adt/cts/transportrequests?user=" + enc(user == null ? "*" : user.toUpperCase(Locale.ROOT))
				+ "&target=true&requestType=KWT&requestStatus=" + enc(st);
		List<AdtTransportRequest> all = AdtTransportRequest.parse(send(AdtRequest.get(path,
				"application/vnd.sap.adt.transportorganizertree.v1+xml"), cancel).body());
		// some releases ignore requestStatus
		return all.stream().filter(t -> st.equals("R") ? t.released() : !t.released()).toList();
	}

	/** One transport request with its tasks and objects; empty if it does not exist. */
	public Optional<AdtTransportRequest> transport(String id, CancelToken cancel) throws IOException {
		String wanted = id.trim().toUpperCase(Locale.ROOT);
		AdtResponse r = exchange(transport, AdtRequest.get("/sap/bc/adt/cts/transportrequests/" + enc(wanted),
				"application/vnd.sap.adt.transportorganizer.v1+xml"), cancel);
		if (r.status() == 404) {
			return Optional.empty();
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		// 7.50 answers an unknown number with the user's whole list
		return AdtTransportRequest.parse(r.body()).stream().filter(t -> t.id().equalsIgnoreCase(wanted)).findFirst();
	}

	/** Version history of a source; empty when the object has none or the type keeps none. */
	public List<AdtRevisions.Revision> revisions(String versionsUri, CancelToken cancel) throws IOException {
		AdtResponse r = exchange(transport, AdtRequest.get(versionsUri, "application/atom+xml;type=feed"), cancel);
		if (r.status() == 404) {
			return List.of();
		}
		if (!r.ok()) {
			throw new AdtException(r.status(), AdtErrors.message(r));
		}
		return AdtRevisions.parse(r.body());
	}

	/** Source text of one version. */
	public String revisionText(String contentUri, CancelToken cancel) throws IOException {
		return send(AdtRequest.get(contentUri, "text/plain"), cancel).body();
	}

	/** The request an object is currently locked in (empty if none or unknown). */
	public String lockedIn(String objectUri, CancelToken cancel) throws IOException {
		AdtResponse r = exchange(transport, AdtRequest.get(AdtObjectRef.objectUri(objectUri) + "/transports",
				"application/vnd.sap.as+xml"), cancel);
		if (!r.ok() || r.body() == null || r.body().isBlank()) {
			return "";
		}
		Matcher m = CORRNR.matcher(r.body());
		return m.find() ? m.group(1).trim() : "";
	}

	/** Lock result: handle plus the transport the object is already assigned to (if any). */
	public record Lock(String handle, String transport, boolean local) {
	}

	private static final Pattern LOCK_HANDLE = Pattern.compile("<LOCK_HANDLE>([^<]*)</LOCK_HANDLE>");
	private static final Pattern CORRNR = Pattern.compile("<CORRNR>([^<]*)</CORRNR>");
	private static final Pattern IS_LOCAL = Pattern.compile("<IS_LOCAL>([^<]*)</IS_LOCAL>");

	static Lock parseLock(String body) throws IOException {
		Matcher h = LOCK_HANDLE.matcher(body);
		if (!h.find()) {
			throw new IOException("ADT lock response without lock handle");
		}
		Matcher c = CORRNR.matcher(body);
		Matcher l = IS_LOCAL.matcher(body);
		return new Lock(h.group(1), c.find() ? c.group(1) : "", l.find() && "X".equals(l.group(1).trim()));
	}

	/**
	 * Writes source code to the SAP system: lock, PUT, unlock, all in one
	 * stateful session. Does not activate.
	 *
	 * @param transport transport request, or {@code null} to use the object's
	 *                  current one (required for non-local objects)
	 */
	public static String writeSource(AdtTransport.Session session, String objectUri, String include, String source,
			String transport, CancelToken cancel) throws IOException {
		return writeSource(session, objectUri, include, source, transport, null, cancel);
	}

	/**
	 * Like {@link #writeSource(AdtTransport.Session, String, String, String, String, CancelToken)},
	 * but with {@code expected} the source is read again under the lock and
	 * the write refused if it is no longer that text, so a change made since
	 * it was read is not overwritten (as ARC-1's {@code expectedSourceHash}).
	 */
	public static String writeSource(AdtTransport.Session session, String objectUri, String include, String source,
			String transport, String expected, CancelToken cancel) throws IOException {
		return withLock(session, objectUri, transport, cancel, (handle, tr) -> {
			if (expected != null) {
				AdtResponse now = exchange(session, AdtRequest.get(AdtObjectRef.sourceUri(objectUri, include),
						"text/plain"), cancel);
				if (!now.ok()) {
					throw new AdtException(now.status(), "Could not read the source again under the lock: "
							+ AdtErrors.message(now));
				}
				if (!expected.equals(now.body())) {
					throw new AdtException(409, "Not saved: the source changed since it was read. Read it again and "
							+ "prepare the change on the current text.");
				}
			}
			StringBuilder path = new StringBuilder(AdtObjectRef.sourceUri(objectUri, include)).append("?lockHandle=")
					.append(enc(handle));
			if (!tr.isBlank()) {
				path.append("&corrNr=").append(enc(tr));
			}
			// service definitions answer 400 "Accept header missing" without one
			AdtResponse put = exchange(session, AdtRequest.put(path.toString(), source, "text/plain; charset=utf-8")
					.withHeader("Accept", "text/plain"), cancel);
			if (!put.ok()) {
				throw new AdtException(put.status(), "Could not write source: " + AdtErrors.message(put));
			}
		});
	}

	/**
	 * Writes {@code source/main} with another media type than ABAP's text,
	 * e.g. the AFF JSON of server-driven objects: lock, PUT, unlock.
	 *
	 * @return the transport request used, empty for local objects
	 */
	public static String writeSourceAs(AdtTransport.Session session, String objectUri, String source,
			String contentType, String transport, CancelToken cancel) throws IOException {
		return withLock(session, objectUri, transport, cancel, (handle, tr) -> {
			String path = objectUri + "/source/main?lockHandle=" + enc(handle) + (tr.isBlank() ? "" : "&corrNr=" + enc(tr));
			AdtResponse put = exchange(session, AdtRequest.put(path, source, contentType), cancel);
			if (!put.ok()) {
				throw new AdtException(put.status(), "Could not write source: " + AdtErrors.message(put));
			}
			if (put.status() == 202) {
				// only 200 and 204 confirm the PUT of an existing resource (ARC-1 #1367)
				throw new AdtException(202, "SAP accepted the source (HTTP 202) but did not confirm that it was saved. "
						+ "Read the object back before changing it again.");
			}
		});
	}

	/** A change made while an object is locked. */
	private interface LockedChange {
		void apply(String lockHandle, String transport) throws IOException;
	}

	/**
	 * Locks {@code objectUri}, runs {@code change} with the lock handle and the
	 * transport request to use, and unlocks, all in one stateful session.
	 *
	 * @return the transport request used, empty for local objects
	 */
	private static String withLock(AdtTransport.Session session, String objectUri, String transport,
			CancelToken cancel, LockedChange change) throws IOException {
		AdtRequest lockReq = AdtRequest.post(objectUri + "?_action=LOCK&accessMode=MODIFY",
				"application/*,application/vnd.sap.as+xml;charset=UTF-8;dataname=com.sap.adt.lock.result", null,
				null);
		AdtResponse lockResp = exchange(session, lockReq, cancel);
		if (!lockResp.ok()) {
			throw new AdtException(lockResp.status(), "Could not lock object: " + AdtErrors.message(lockResp));
		}
		Lock lock = parseLock(lockResp.body());
		try {
			String tr = transport != null && !transport.isBlank() ? transport : lock.transport();
			if (!lock.local() && (tr == null || tr.isBlank())) {
				throw new AdtException(400,
						"The object is not local ($TMP) and has no transport request. Ask the developer for one.");
			}
			change.apply(lock.handle(), tr == null ? "" : tr);
			return tr == null ? "" : tr;
		} finally {
			// an unlock failure must not hide the outcome of the write; the lock ends with the session anyway
			try {
				exchange(session, AdtRequest.post(objectUri + "?_action=UNLOCK&lockHandle=" + enc(lock.handle()), null,
						null, null), CancelToken.NONE);
			} catch (IOException e) {
				Log.warn("adt", "unlock of " + objectUri + " failed: " + e.getMessage());
			}
		}
	}

	// ---- text elements ---------------------------------------------------------

	/** Type of a text pool in transports and the inactive-objects list. */
	public static final String TEXT_POOL = "REPT";

	/**
	 * Type and name of the object a text pool belongs to: {@code ZCL_A====CP}
	 * is the pool of class ZCL_A, {@code SAPLZFG} that of function group ZFG,
	 * any other name a program's.
	 */
	static String[] textPoolOwner(String name) {
		String n = name.trim().toUpperCase(Locale.ROOT);
		if (n.contains("=")) {
			return new String[] { "CLAS", n.substring(0, n.indexOf('=')) };
		}
		if (n.startsWith("SAPL") && n.length() > 4) {
			return new String[] { "FUGR", n.substring(4) };
		}
		return new String[] { "PROG", n };
	}

	/** The owner of a text pool URI as {type, name}, e.g. {PROG, ZREP}; {@code null} for other URIs. */
	static String[] textPoolOwnerOfUri(String uri) {
		Matcher m = TEXT_POOL_URI.matcher(uri == null ? "" : uri);
		if (!m.find()) {
			return null;
		}
		String type = switch (m.group(1)) {
		case "classes" -> "CLAS";
		case "functiongroups" -> "FUGR";
		default -> "PROG";
		};
		return new String[] { type, URLDecoder.decode(m.group(2), StandardCharsets.UTF_8)
				.toUpperCase(Locale.ROOT) };
	}

	private static final Pattern TEXT_POOL_URI = Pattern.compile("/textelements/(programs|classes|functiongroups)/([^/?#]+)");

	/**
	 * The text pool of each object, for the pools with saved but not activated
	 * texts in the developer's inactive-objects list. ADT keeps written texts
	 * inactive until the pool is activated; activating the program alone
	 * leaves them so.
	 */
	public List<AdtObjectRef> inactiveTextPools(List<AdtObjectRef> owners, CancelToken cancel) throws IOException {
		AdtResponse r = exchange(transport, AdtRequest.get("/sap/bc/adt/activation/inactiveobjects",
				"application/vnd.sap.adt.inactivectsobjects.v1+xml, application/xml;q=0.8"), cancel);
		return r.ok() ? inactiveTextPools(r.body(), owners) : List.of();
	}

	static List<AdtObjectRef> inactiveTextPools(String xml, List<AdtObjectRef> owners) throws IOException {
		List<AdtObjectRef> out = new ArrayList<>();
		if (xml == null || xml.isBlank()) {
			return out;
		}
		Document doc = AdtXml.parse(xml);
		List<Element> refs = new ArrayList<>(AdtXml.elements(doc, "ref"));
		refs.addAll(AdtXml.elements(doc, "objectReference"));
		for (Element e : refs) {
			String uri = AdtXml.attr(e, "uri");
			String[] owner = textPoolOwnerOfUri(uri);
			if (owner == null && AdtXml.attr(e, "type").toUpperCase(Locale.ROOT).startsWith(TEXT_POOL)) {
				owner = textPoolOwner(AdtXml.attr(e, "name"));
			}
			if (owner == null) {
				continue;
			}
			for (AdtObjectRef o : owners) {
				String type = o.type() == null ? "" : o.type().toUpperCase(Locale.ROOT);
				if (o.name().equalsIgnoreCase(owner[1]) && type.startsWith(owner[0])) {
					AdtObjectRef pool = new AdtObjectRef(textElementsUri(owner[0], owner[1]), owner[1], TEXT_POOL, "",
							"");
					if (!out.contains(pool)) {
						out.add(pool);
					}
				}
			}
		}
		return out;
	}

	/** Parts of a text pool: text symbols, selection texts, list headings. */
	public static final List<String> TEXT_PARTS = List.of("symbols", "selections", "headings");

	/**
	 * URI of the text pool of a program, class or function group on ADT's
	 * textelements service; the pool is locked and written on its own, apart
	 * from the source.
	 */
	static String textElementsUri(String type, String name) throws AdtException {
		String t = type == null ? "" : type.toUpperCase(Locale.ROOT);
		String collection = switch (t.contains("/") ? t.substring(0, t.indexOf('/')) : t) {
		case "PROG" -> "programs";
		case "CLAS" -> "classes";
		case "FUGR" -> "functiongroups";
		default -> throw new AdtException(400,
				"Text elements exist for programs (PROG), classes (CLAS) and function groups (FUGR), not for " + type
						+ ".");
		};
		return "/sap/bc/adt/textelements/" + collection + "/" + enc(name.trim().toLowerCase(Locale.ROOT));
	}

	private static String textMediaType(String part) throws AdtException {
		if (!TEXT_PARTS.contains(part)) {
			throw new AdtException(400, "Unknown text element part '" + part + "'; use one of " + TEXT_PARTS + ".");
		}
		return "application/vnd.sap.adt.textelements." + part + ".v1";
	}

	/**
	 * One part of a text pool as ADT sends it: {@code @MaxLength:20} and
	 * {@code 001=Text} lines for symbols, {@code P_NAME=Text} for selection
	 * texts, {@code listHeader=…} and {@code columnHeader_1=…} for headings.
	 */
	public String textElements(String type, String name, String part, CancelToken cancel) throws IOException {
		String mediaType = textMediaType(part);
		return send(AdtRequest.get(textElementsUri(type, name) + "/source/" + part, mediaType), cancel).body();
	}

	/**
	 * Replaces one part of a text pool, in the form SAP accepts
	 * ({@link AdtTextPool#normalize}). SAP keeps the texts inactive until the
	 * pool is activated.
	 *
	 * @return the transport request used, empty for local objects
	 */
	public static String writeTextElements(AdtTransport.Session session, String type, String name, String part,
			String texts, String transport, CancelToken cancel) throws IOException {
		String mediaType = textMediaType(part);
		if (type.toUpperCase(Locale.ROOT).startsWith("CLAS") && !part.equals("symbols")) {
			throw new AdtException(400, "Classes only have text symbols; selection texts and headings belong to programs.");
		}
		String uri = textElementsUri(type, name);
		String body = AdtTextPool.normalize(part, texts);
		return withLock(session, uri, transport, cancel, (handle, tr) -> {
			StringBuilder path = new StringBuilder(uri).append("/source/").append(part).append("?lockHandle=")
					.append(enc(handle));
			if (!tr.isBlank()) {
				path.append("&corrNr=").append(enc(tr));
			}
			// SAP wants the part's media type as Accept as well, else it answers 400
			AdtResponse put = exchange(session,
					AdtRequest.put(path.toString(), body, mediaType).withHeader("Accept", mediaType), cancel);
			if (!put.ok()) {
				throw new AdtException(put.status(), "Could not write the text elements: " + AdtErrors.message(put));
			}
		});
	}

	// ---- checks --------------------------------------------------------------

	/** One message of a syntax check, ATC run or activation. */
	public record Message(String severity, String text, String uri, int line) {

		public String format() {
			String include = include();
			return severity + (line > 0 ? " line " + line : "") + (include.isEmpty() ? "" : " in include " + include)
					+ ": " + text;
		}

		/**
		 * The include the message is about: a class include
		 * ({@code testclasses}, {@code definitions} …) or the include of a
		 * program or function group ({@code lzfgf01}); empty for the main
		 * source. Line numbers count within it.
		 */
		public String include() {
			Matcher m = INCLUDE.matcher(uri == null ? "" : uri);
			return m.find() ? m.group(1).replaceAll("(?i)%2f", "/").toLowerCase(Locale.ROOT) : "";
		}
	}

	private static final Pattern INCLUDE = Pattern.compile("/includes/([^/?#;]+)");

	private static final Pattern START = Pattern.compile("#start=(\\d+)");

	static int lineOf(String uri) {
		Matcher m = START.matcher(uri == null ? "" : uri);
		return m.find() ? Integer.parseInt(m.group(1)) : 0;
	}

	/**
	 * Syntax check. With {@code source} the given (e.g. unsaved) code is
	 * checked instead of the saved version.
	 */
	public List<Message> syntaxCheck(String objectUri, String source, CancelToken cancel) throws IOException {
		return syntaxCheck(objectUri, source, true, cancel);
	}

	/**
	 * Syntax check. Without {@code source}, {@code inactive} picks the saved
	 * version to check: the inactive one only exists after a save without
	 * activation; checking it for an active-only object reports an empty
	 * source ("REPORT/PROGRAM statement is missing").
	 */
	public List<Message> syntaxCheck(String objectUri, String source, boolean inactive, CancelToken cancel)
			throws IOException {
		IncludeContext context = includeContext(objectUri, cancel);
		if (context.mains() > 1) {
			return List.of(context.ambiguous(objectUri));
		}
		StringBuilder body = new StringBuilder()
				.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
				.append("<chkrun:checkObjectList xmlns:chkrun=\"http://www.sap.com/adt/checkrun\" xmlns:adtcore=\"http://www.sap.com/adt/core\">")
				.append("<chkrun:checkObject adtcore:uri=\"").append(AdtXml.escape(context.uri(objectUri)))
				.append("\" chkrun:version=\"").append(source != null || inactive ? "inactive" : "active").append("\">");
		if (source != null) {
			body.append("<chkrun:artifacts><chkrun:artifact chkrun:contentType=\"text/plain; charset=utf-8\" chkrun:uri=\"")
					.append(AdtXml.escape(AdtObjectRef.sourceUri(objectUri, null))).append("\"><chkrun:content>")
					.append(Base64.getEncoder().encodeToString(source.getBytes(StandardCharsets.UTF_8)))
					.append("</chkrun:content></chkrun:artifact></chkrun:artifacts>");
		}
		body.append("</chkrun:checkObject></chkrun:checkObjectList>");
		return runCheck(body.toString(), cancel);
	}

	/**
	 * Syntax check of several saved objects in one run; objects matching
	 * {@code inactive} are checked in their inactive version, the others in
	 * the active one.
	 */
	public List<Message> syntaxCheck(List<String> objectUris, Predicate<String> inactive, CancelToken cancel)
			throws IOException {
		StringBuilder body = new StringBuilder()
				.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
				.append("<chkrun:checkObjectList xmlns:chkrun=\"http://www.sap.com/adt/checkrun\" xmlns:adtcore=\"http://www.sap.com/adt/core\">");
		for (String uri : objectUris) {
			body.append("<chkrun:checkObject adtcore:uri=\"").append(AdtXml.escape(includeContext(uri, cancel).uri(uri)))
					.append("\" chkrun:version=\"").append(inactive.test(uri) ? "inactive" : "active").append("\"/>");
		}
		body.append("</chkrun:checkObjectList>");
		return runCheck(body.toString(), cancel);
	}

	/**
	 * The main program a program include is checked and activated in. SAP
	 * checks an include only within a main program, and 7.50 activates one only
	 * with it ("Select a master program"); Eclipse and ARC-1 pass it as
	 * {@code ?context=}. The include's metadata names it ({@code contextRef})
	 * only when there is exactly one.
	 *
	 * @param main  URI of the only main program, null if there is none or several
	 * @param mains number of main programs SAP counts
	 */
	record IncludeContext(String main, int mains) {

		static final IncludeContext NONE = new IncludeContext(null, 0);

		/** The URI to check or activate: with the main program as context where there is one. */
		String uri(String objectUri) {
			return main == null ? objectUri : objectUri + "?context=" + enc(main);
		}

		Message ambiguous(String objectUri) {
			String name = objectUri.substring(objectUri.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT);
			return new Message("Warning", "Not checked: include " + name + " belongs to " + mains + " main programs, and "
					+ "SAP checks an include only within one of them. Check the program or function group that includes "
					+ "it instead.", "", 0);
		}
	}

	/** See {@link IncludeContext}; any other object, or an include whose metadata cannot be read, has none. */
	IncludeContext includeContext(String objectUri, CancelToken cancel) throws IOException {
		if (!objectUri.startsWith(AdtObjectRef.PROGRAM_INCLUDES) || objectUri.contains("?")
				|| objectUri.indexOf('/', AdtObjectRef.PROGRAM_INCLUDES.length()) >= 0) {
			return IncludeContext.NONE;
		}
		AdtResponse r = exchange(transport, AdtRequest.get(objectUri, "application/*"), cancel);
		if (!r.ok()) {
			return IncludeContext.NONE; // SAP's own answer to the check or activation tells what is wrong
		}
		return parseIncludeContext(r.body());
	}

	static IncludeContext parseIncludeContext(String xml) {
		try {
			Element root = AdtXml.parse(xml).getDocumentElement();
			if (!"abapInclude".equals(root.getLocalName())) {
				return IncludeContext.NONE;
			}
			int count;
			try {
				count = Integer.parseInt(AdtXml.attr(root, "contextRefCount").trim());
			} catch (NumberFormatException e) {
				count = 0;
			}
			List<Element> refs = AdtXml.elements(root, "contextRef");
			String uri = refs.size() == 1 ? AdtXml.attr(refs.get(0), "uri") : "";
			// 8.16 lists no main program it never generated; the URI goes into a query, so only plain ADT paths
			if (count == 1 && uri.matches("/sap/bc/adt/[A-Za-z0-9_%/.$-]+") && !uri.contains("..")) {
				return new IncludeContext(uri, 1);
			}
			return new IncludeContext(null, count);
		} catch (IOException | RuntimeException e) {
			return IncludeContext.NONE;
		}
	}

	private List<Message> runCheck(String body, CancelToken cancel) throws IOException {
		AdtResponse r = send(AdtRequest.post("/sap/bc/adt/checkruns?reporters=abapCheckRun",
				"application/vnd.sap.adt.checkmessages+xml", body, "application/vnd.sap.adt.checkobjects+xml"),
				cancel);
		return parseCheckMessages(r.body());
	}

	static List<Message> parseCheckMessages(String xml) throws IOException {
		List<Message> out = new ArrayList<>();
		for (Element e : AdtXml.elements(AdtXml.parse(xml), "checkMessage")) {
			String uri = AdtXml.attr(e, "uri");
			out.add(new Message(severity(AdtXml.attr(e, "type")), AdtXml.attr(e, "shortText"), uri, lineOf(uri)));
		}
		return out;
	}

	static String severity(String code) {
		return switch (code.toUpperCase(Locale.ROOT)) {
		case "E", "A", "X" -> "Error";
		case "W" -> "Warning";
		default -> "Info";
		};
	}

	/** Newer systems reject a plain application/xml Accept header with HTTP 406. */
	static final String UNIT_RESULT_TYPES = "application/vnd.sap.adt.abapunit.testruns.result.v2+xml, "
			+ "application/vnd.sap.adt.abapunit.testruns.result.v1+xml;q=0.9, application/xml;q=0.8";

	/** ABAP Unit run; returns a readable summary. */
	public String runUnitTests(String objectUri, CancelToken cancel) throws IOException {
		return runUnitTests(List.of(objectUri), cancel);
	}

	/** ABAP Unit run over several objects; returns a readable summary. */
	public String runUnitTests(List<String> objectUris, CancelToken cancel) throws IOException {
		return unitTestResult(objectUris, false, cancel).summary();
	}

	/**
	 * Outcome of an ABAP Unit run.
	 *
	 * @param methods test methods executed
	 * @param failed  test methods with an alert
	 * @param details failures and notes, one per line
	 */
	public record UnitResult(int methods, int failed, String details) {

		public String summary() {
			return (methods == 0 ? "No test methods were executed.\n"
					: (methods - failed) + " of " + methods + " test methods passed.\n") + details;
		}
	}

	/**
	 * ABAP Unit run over several objects.
	 *
	 * @param withProgram name the tested object in front of each failure, for runs over many objects
	 */
	public UnitResult unitTestResult(List<String> objectUris, boolean withProgram, CancelToken cancel)
			throws IOException {
		StringBuilder refs = new StringBuilder();
		for (String uri : objectUris) {
			refs.append("<adtcore:objectReference adtcore:uri=\"").append(AdtXml.escape(uri)).append("\"/>");
		}
		String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
				+ "<aunit:runConfiguration xmlns:aunit=\"http://www.sap.com/adt/aunit\">"
				+ "<external><coverage active=\"false\"/></external>"
				+ "<options><uriType value=\"semantic\"/>"
				+ "<testDeterminationStrategy sameProgram=\"true\" assignedTests=\"false\"/>"
				+ "<testRiskLevels harmless=\"true\" dangerous=\"true\" critical=\"true\"/>"
				+ "<testDurations short=\"true\" medium=\"true\" long=\"true\"/>"
				+ "<withNavigationUri enabled=\"false\"/></options>"
				+ "<adtcore:objectSets xmlns:adtcore=\"http://www.sap.com/adt/core\"><objectSet kind=\"inclusive\">"
				+ "<adtcore:objectReferences>" + refs
				+ "</adtcore:objectReferences></objectSet></adtcore:objectSets></aunit:runConfiguration>";
		AdtResponse r = send(AdtRequest.post("/sap/bc/adt/abapunit/testruns", UNIT_RESULT_TYPES, body,
				"application/vnd.sap.adt.abapunit.testruns.config.v4+xml"), cancel);
		return parseUnitResult(r.body(), withProgram);
	}

	static String summarizeUnitResult(String xml) throws IOException {
		return parseUnitResult(xml, false).summary();
	}

	static UnitResult parseUnitResult(String xml, boolean withProgram) throws IOException {
		Document doc = AdtXml.parse(xml);
		StringBuilder sb = new StringBuilder();
		int methods = 0;
		int failed = 0;
		for (Element cls : AdtXml.elements(doc, "testClass")) {
			for (Element m : AdtXml.elements(cls, "testMethod")) {
				methods++;
				List<Element> alerts = AdtXml.elements(m, "alert");
				if (!alerts.isEmpty()) {
					failed++;
					sb.append("FAILED ");
					String program = withProgram ? programOf(cls) : "";
					if (!program.isEmpty()) {
						sb.append(program).append(": ");
					}
					sb.append(AdtXml.attr(cls, "name")).append("->").append(AdtXml.attr(m, "name")).append('\n');
					for (Element a : alerts) {
						sb.append("  [").append(AdtXml.attr(a, "severity")).append("] ");
						List<Element> titles = AdtXml.elements(a, "title");
						sb.append(titles.isEmpty() ? AdtXml.attr(a, "kind") : AdtXml.text(titles.get(0))).append('\n');
						for (Element d : AdtXml.elements(a, "detail")) {
							String t = AdtXml.attr(d, "text");
							if (!t.isEmpty()) {
								sb.append("    ").append(t).append('\n');
							}
						}
					}
				}
			}
		}
		// Alerts on program or class level (e.g. no tests found, syntax errors)
		for (Element prog : AdtXml.elements(doc, "program")) {
			for (Element a : AdtXml.elements(prog, "alert")) {
				if (a.getParentNode() != null && a.getParentNode().getParentNode() == prog) {
					List<Element> titles = AdtXml.elements(a, "title");
					sb.append("Note: ");
					if (withProgram && !AdtXml.attr(prog, "name").isEmpty()) {
						sb.append(AdtXml.attr(prog, "name")).append(": ");
					}
					sb.append(titles.isEmpty() ? AdtXml.attr(a, "kind") : AdtXml.text(titles.get(0))).append('\n');
				}
			}
		}
		return new UnitResult(methods, failed, sb.toString());
	}

	/** Name of the program element a test class belongs to, empty if none. */
	private static String programOf(Element cls) {
		for (Node n = cls.getParentNode(); n != null; n = n.getParentNode()) {
			if (n instanceof Element e && "program".equals(e.getLocalName())) {
				return AdtXml.attr(e, "name");
			}
		}
		return "";
	}

	/** ATC check with the given variant (or the configured one, or the system default). */
	public List<Message> atcCheck(String objectUri, String variant, CancelToken cancel) throws IOException {
		return atcCheck(List.of(objectUri), variant, cancel);
	}

	/**
	 * One ATC run over several objects with the given variant (or the
	 * configured one, or the system default). A variant whose checks run in
	 * another system (remote ATC over an RFC destination) that cannot be
	 * reached is replaced by the system's own default, see {@link #atcNote()}.
	 */
	public List<Message> atcCheck(List<String> objectUris, String variant, CancelToken cancel) throws IOException {
		return atcCheck(objectUris, variant, ATC_MAX_VERDICTS, cancel);
	}

	/** Findings one ATC run returns by default. */
	static final int ATC_MAX_VERDICTS = 100;

	/**
	 * As {@link #atcCheck(List, String, CancelToken)}, returning at most
	 * {@code maxVerdicts} findings.
	 */
	public List<Message> atcCheck(List<String> objectUris, String variant, int maxVerdicts, CancelToken cancel)
			throws IOException {
		atcNote = "";
		String v = variant == null || variant.isBlank() ? atcVariant : variant.trim().toUpperCase(Locale.ROOT);
		if (v.isBlank()) {
			v = atcDefaultVariant(cancel);
		}
		// without a scope the failure cannot be told apart from another system's
		String key = cacheScope == null ? null : cacheScope + "|" + v;
		Long failed = key == null ? null : UNREACHABLE_VARIANTS.get(key);
		String reason = null;
		if (failed != null && System.currentTimeMillis() - failed < UNREACHABLE_FOR_MILLIS) {
			reason = "it failed a few minutes ago";
		} else {
			try {
				return runAtc(objectUris, v, maxVerdicts, cancel);
			} catch (AdtException e) {
				if (!isRemoteFailure(e)) {
					throw e;
				}
				if (key != null) {
					UNREACHABLE_VARIANTS.put(key, System.currentTimeMillis());
				}
				reason = e.getMessage();
			}
		}
		String fallback = atcDefaultVariant(cancel);
		if (fallback.equalsIgnoreCase(v)) {
			fallback = "DEFAULT";
		}
		if (fallback.equalsIgnoreCase(v)) {
			throw new AdtException(500, "ATC with variant " + v + " is not possible: " + reason);
		}
		List<Message> out = runAtc(objectUris, fallback, maxVerdicts, cancel);
		atcNote = "ATC ran with the local variant " + fallback + " instead of " + v + ", whose checks run in another "
				+ "system that is not reachable (" + reason + "). Tell the developer; the remote checks are missing.";
		return out;
	}

	/** Variants whose remote check system failed, by system and variant, with the time of the failure. */
	private static final Map<String, Long> UNREACHABLE_VARIANTS = new ConcurrentHashMap<>();
	/** How long a variant whose remote system failed is skipped; each try costs about 45 seconds. */
	static final long UNREACHABLE_FOR_MILLIS = 15 * 60_000L;

	private String atcNote = "";

	/** How the last {@link #atcCheck} deviated from the asked variant; empty when it did not. */
	public String atcNote() {
		return atcNote;
	}

	/** A remote ATC run whose central check system cannot be reached, e.g. "Comm failure for dest A4C_BTP". */
	static boolean isRemoteFailure(AdtException e) {
		String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
		return e.status() >= 500 && (m.contains("comm failure") || m.contains("communication failure")
				|| m.contains("system failure") || m.contains("for dest") || m.contains("rfc destination"));
	}

	private List<Message> runAtc(List<String> objectUris, String v, int maxVerdicts, CancelToken cancel)
			throws IOException {
		String worklist = send(AdtRequest.post("/sap/bc/adt/atc/worklists?checkVariant=" + enc(v), "text/plain", null,
				null), cancel).body().trim();
		String run = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><atc:run maximumVerdicts=\"" + maxVerdicts
				+ "\" xmlns:atc=\"http://www.sap.com/adt/atc\">"
				+ "<objectSets xmlns:adtcore=\"http://www.sap.com/adt/core\"><objectSet kind=\"inclusive\"><adtcore:objectReferences>"
				+ objectUris.stream().map(u -> "<adtcore:objectReference adtcore:uri=\"" + AdtXml.escape(u) + "\"/>")
						.collect(Collectors.joining())
				+ "</adtcore:objectReferences></objectSet></objectSets></atc:run>";
		AdtResponse started = send(AdtRequest.post("/sap/bc/adt/atc/runs?worklistId=" + enc(worklist)
				+ "&clientWait=false", "application/xml", run, "application/xml"), cancel);
		String status = atcRunStatusPath(started.header("location"));
		if (status != null) {
			awaitAtcRun(status, cancel);
		} // else an older release that ran the checks before answering
		AdtResponse result = send(AdtRequest.get(
				"/sap/bc/adt/atc/worklists/" + enc(worklist) + "?includeExemptedFindings=false",
				"application/atc.worklist.v1+xml"), cancel);
		return parseAtcFindings(result.body());
	}

	/** How long an ATC run is awaited at most; a large package can take many minutes. */
	static final long ATC_RUN_MAX_MILLIS = 30 * 60_000L;
	private static final String ATC_RUNS = "/sap/bc/adt/atc/runs/";

	/**
	 * The run status path from the {@code Location} of an asynchronous ATC
	 * run, e.g. {@code /sap/bc/adt/atc/runs/0050…}; {@code null} if there is
	 * none or it is not a run of this system.
	 */
	static String atcRunStatusPath(String location) {
		if (location == null || location.isBlank()) {
			return null;
		}
		String p = location.trim().replaceFirst("^https?://[^/]+", "");
		int q = p.indexOf('?');
		if (q >= 0) {
			p = p.substring(0, q);
		}
		if (!p.startsWith(ATC_RUNS) || p.contains("..")) {
			return null;
		}
		String id = p.substring(ATC_RUNS.length());
		return id.isEmpty() || id.contains("/") ? null : p;
	}

	/** Polls an ATC run until SAP reports it completed; throws when it failed, took too long or was cancelled. */
	private void awaitAtcRun(String statusPath, CancelToken cancel) throws IOException {
		long end = System.currentTimeMillis() + ATC_RUN_MAX_MILLIS;
		long wait = 300;
		while (true) {
			String body = send(AdtRequest.get(statusPath, "application/vnd.sap.atc.run.v1+xml"), cancel).body();
			String status = parseAtcRunStatus(body);
			String s = status.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
			if (s.isEmpty() || s.equals("completed") || s.equals("finished")) {
				// an answer without a status cannot be awaited; the worklist shows what there is
				return;
			}
			if (List.of("not created", "failed", "cancelled", "canceled", "aborted", "error").contains(s)) {
				// SAP's texts, e.g. a communication failure of a remote check system
				String text = AdtXml.text(AdtXml.parse(body).getDocumentElement()).replaceAll("\\s+", " ");
				throw new AdtException(500, "The ATC run ended with status " + status
						+ (text.isEmpty() ? "." : ": " + Log.clip(text, 300)));
			}
			if (cancel.isCancelled()) {
				throw new IOException("ATC run cancelled.");
			}
			if (System.currentTimeMillis() + wait > end) {
				throw new AdtException(504, "The ATC run did not finish within " + ATC_RUN_MAX_MILLIS / 60_000
						+ " minutes" + (status.isEmpty() ? "." : " (status " + status + ")."));
			}
			try {
				Thread.sleep(wait);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new java.io.InterruptedIOException("ATC run interrupted.");
			}
			wait = Math.min(2_000, wait * 2);
		}
	}

	/** The {@code status} of an ATC run ({@code <atc:run status="Completed"/>}), empty if missing. */
	static String parseAtcRunStatus(String xml) throws IOException {
		if (xml == null || xml.isBlank()) {
			return "";
		}
		Element root = AdtXml.parse(xml).getDocumentElement();
		return "run".equals(root.getLocalName()) ? AdtXml.attr(root, "status").trim() : "";
	}

	/** The check variant of a run: the given one, else the one of Bella's preferences, else the system's. */
	String checkVariant(String given, CancelToken cancel) {
		if (given != null && !given.isBlank()) {
			return given.trim().toUpperCase(Locale.ROOT);
		}
		return atcVariant.isEmpty() ? atcDefaultVariant(cancel) : atcVariant;
	}

	private String atcDefaultVariant(CancelToken cancel) {
		try {
			AdtResponse r = exchange(transport, AdtRequest.get("/sap/bc/adt/atc/customizing", "application/xml"), cancel);
			if (r.ok()) {
				for (Element p : AdtXml.elements(AdtXml.parse(r.body()), "property")) {
					if ("systemCheckVariant".equals(AdtXml.attr(p, "name"))) {
						return AdtXml.attr(p, "value");
					}
				}
			}
		} catch (IOException e) {
			// fall back below
		}
		return "DEFAULT";
	}

	static List<Message> parseAtcFindings(String xml) throws IOException {
		List<Message> out = new ArrayList<>();
		for (Element f : AdtXml.elements(AdtXml.parse(xml), "finding")) {
			String prio = AdtXml.attr(f, "priority");
			String sev = switch (prio) {
			case "1" -> "Error";
			case "2" -> "Warning";
			default -> "Info";
			};
			String location = AdtXml.attr(f, "location");
			String title = AdtXml.attr(f, "messageTitle");
			String check = AdtXml.attr(f, "checkTitle");
			out.add(new Message(sev, check.isEmpty() ? title : check + ": " + title, location, lineOf(location)));
		}
		// errors first, then warnings, then infos; within a priority by object and line
		out.sort(Comparator.comparingInt((Message m) -> atcRank(m.severity()))
				.thenComparing(m -> objectUri(m.uri()))
				.thenComparingInt(Message::line));
		return out;
	}

	private static int atcRank(String severity) {
		return switch (severity) {
		case "Error" -> 0;
		case "Warning" -> 1;
		default -> 2;
		};
	}

	private static String objectUri(String uri) {
		return uri == null ? "" : AdtObjectRef.objectUri(uri);
	}

	/** Where-used list. */
	public List<AdtObjectRef> whereUsed(String objectUri, CancelToken cancel) throws IOException {
		return usages(objectUri, cancel).stream().map(Usage::ref).toList();
	}

	/**
	 * One entry of a where-used list.
	 *
	 * @param direct    SAP grades the use as direct (false for uses through another object)
	 * @param container a package or group node that only holds other entries
	 */
	public record Usage(AdtObjectRef ref, boolean direct, boolean container) {
	}

	/** Where-used list with SAP's grading of each use. */
	public List<Usage> usages(String objectUri, CancelToken cancel) throws IOException {
		String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
				+ "<usagereferences:usageReferenceRequest xmlns:usagereferences=\"http://www.sap.com/adt/ris/usageReferences\">"
				+ "<usagereferences:affectedObjects/></usagereferences:usageReferenceRequest>";
		AdtResponse r = send(AdtRequest.post(
				"/sap/bc/adt/repository/informationsystem/usageReferences?uri=" + enc(objectUri),
				"application/vnd.sap.adt.repository.usagereferences.result.v1+xml", body,
				"application/vnd.sap.adt.repository.usagereferences.request.v1+xml"), cancel);
		return parseUsages(r.body());
	}

	static List<Usage> parseUsages(String xml) throws IOException {
		List<Usage> out = new ArrayList<>();
		List<Element> entries = AdtXml.elements(AdtXml.parse(xml), "referencedObject");
		// entries holding typed objects, e.g. a function group above its function module, a program above its include
		Set<String> parents = new HashSet<>();
		for (Element e : entries) {
			List<Element> adt = AdtXml.elements(e, "adtObject");
			if (!AdtXml.attr(adt.isEmpty() ? e : adt.get(0), "type").isEmpty()) {
				parents.add(AdtXml.attr(e, "parentUri"));
			}
		}
		for (Element e : entries) {
			String uri = AdtXml.attr(e, "uri");
			List<Element> adt = AdtXml.elements(e, "adtObject");
			Element src = adt.isEmpty() ? e : adt.get(0);
			String name = AdtXml.attr(src, "name");
			if (name.isEmpty()) {
				continue;
			}
			List<Element> pkg = AdtXml.elements(src, "packageRef");
			String type = AdtXml.attr(src, "type");
			String usage = AdtXml.attr(e, "usageInformation");
			// canHaveChildren only means the entry can be expanded: SAP sets it on using views and behavior
			// definitions too. Containers are packages, the untyped parts below a class (local
			// implementation, test classes) and entries with typed objects below them.
			boolean container = type.isEmpty() || type.toUpperCase(Locale.ROOT).startsWith("DEVC")
					|| !uri.isEmpty() && parents.contains(uri);
			out.add(new Usage(new AdtObjectRef(uri.isEmpty() ? AdtXml.attr(src, "uri") : uri, name, type,
					pkg.isEmpty() ? "" : AdtXml.attr(pkg.get(0), "name"), AdtXml.attr(src, "description")),
					usage.isEmpty() || usage.contains("gradeDirect"), container));
		}
		return out;
	}

	/**
	 * Rows of a table or view read through ADT's data preview (the SQL console
	 * of ADT). Only SELECT statements are sent; SAP checks the developer's
	 * authorization for the data.
	 *
	 * @param sql     ABAP SQL SELECT, e.g. {@code SELECT matnr, mtart FROM mara WHERE mtart = 'FERT'}
	 * @param maxRows rows SAP returns at most
	 */
	public TableData tableContents(String sql, int maxRows, CancelToken cancel) throws IOException {
		String statement = sql == null ? "" : sql.strip();
		while (statement.endsWith(".") || statement.endsWith(";")) {
			statement = statement.substring(0, statement.length() - 1).strip();
		}
		String head = statement.toUpperCase(Locale.ROOT);
		String outsideLiterals = SQL_LITERAL.matcher(statement).replaceAll("''");
		if (!(head.startsWith("SELECT ") || head.startsWith("WITH ")) || outsideLiterals.contains(";")) {
			throw new AdtException(400, "Only a single SELECT statement can be run.");
		}
		AdtResponse r = send(AdtRequest.post("/sap/bc/adt/datapreview/freestyle?rowNumber=" + maxRows,
				"application/xml, application/vnd.sap.adt.datapreview.table.v1+xml", fitSqlLines(statement),
				"text/plain"), cancel);
		TableData data = parseTableData(r.body());
		// SAP sometimes returns one row more than asked for
		return data.rows().size() <= maxRows ? data
				: new TableData(data.columns(), data.rows().subList(0, maxRows), Math.max(data.totalRows(), maxRows));
	}

	/** SAP's freestyle SQL handler cuts every line after this many characters (7.58, 8.16; found by ARC-1). */
	static final int SQL_LINE_MAX = 255;

	/**
	 * The statement in lines of at most {@link #SQL_LINE_MAX} characters,
	 * broken at blanks outside literals, joined with CRLF: older releases do
	 * not recognize a bare LF (ARC-1 #955).
	 *
	 * @throws AdtException if a line cannot be broken safely
	 */
	static String fitSqlLines(String sql) throws AdtException {
		List<String> out = new ArrayList<>();
		for (String line : sql.split("\\r?\\n", -1)) {
			if (line.length() > SQL_LINE_MAX && line.startsWith("*")) {
				throw new AdtException(400, SQL_LINE_REFUSAL);
			}
			int start = 0;
			while (line.length() - start > SQL_LINE_MAX) {
				int at = sqlLineBreak(line, start);
				if (at < 0) {
					throw new AdtException(400, SQL_LINE_REFUSAL);
				}
				out.add(line.substring(start, at));
				start = at + 1;
			}
			out.add(line.substring(start));
		}
		return String.join("\r\n", out);
	}

	private static final String SQL_LINE_REFUSAL = "The SQL statement has a line SAP would cut after " + SQL_LINE_MAX
			+ " characters that cannot be broken safely (a long literal or comment). Add line breaks between the tokens.";

	/** Last blank before the limit that is outside a literal and does not start a comment line; -1 if none. */
	private static int sqlLineBreak(String line, int start) {
		int found = -1;
		char quote = 0;
		int limit = Math.min(line.length() - 1, start + SQL_LINE_MAX);
		for (int i = start; i <= limit; i++) {
			char ch = line.charAt(i);
			if (quote != 0) {
				if (ch == quote) {
					if (i + 1 < line.length() && line.charAt(i + 1) == quote) {
						i++; // doubled delimiter inside the literal
					} else {
						quote = 0;
					}
				}
				continue;
			}
			if (ch == '\'' || ch == '`') {
				quote = ch;
			} else if (ch == '"' || ch == '|') {
				break; // a comment or a string template
			} else if ((ch == ' ' || ch == '\t') && i > start
					&& !(i + 1 < line.length() && line.charAt(i + 1) == '*')) {
				found = i;
			}
		}
		return found;
	}

	/**
	 * Result of the data preview.
	 *
	 * @param columns   column names in order
	 * @param rows      cell values per row
	 * @param totalRows rows the statement found in total; may exceed {@code rows.size()}
	 */
	/** ABAP SQL string literals ('…' with '' as escape, and `…`), so a ';' inside one is allowed. */
	private static final Pattern SQL_LITERAL = Pattern.compile("'(?:[^']|'')*'|`(?:[^`]|``)*`");

	public record TableData(List<String> columns, List<List<String>> rows, int totalRows) {
	}

	/** The data preview sends the values column by column; this turns them into rows. */
	static TableData parseTableData(String xml) throws IOException {
		Document doc = AdtXml.parse(xml);
		List<String> columns = new ArrayList<>();
		List<List<String>> values = new ArrayList<>();
		for (Element col : AdtXml.elements(doc, "columns")) {
			List<Element> meta = AdtXml.elements(col, "metadata");
			columns.add(meta.isEmpty() ? "COL" + (columns.size() + 1) : AdtXml.attr(meta.get(0), "name"));
			List<String> cells = new ArrayList<>();
			for (Element d : AdtXml.elements(col, "data")) {
				cells.add(d.getTextContent() == null ? "" : d.getTextContent());
			}
			values.add(cells);
		}
		int rowCount = values.stream().mapToInt(List::size).max().orElse(0);
		List<List<String>> rows = new ArrayList<>();
		for (int i = 0; i < rowCount; i++) {
			List<String> row = new ArrayList<>();
			for (List<String> cells : values) {
				row.add(i < cells.size() ? cells.get(i) : "");
			}
			rows.add(row);
		}
		int total = rowCount;
		List<Element> totals = AdtXml.elements(doc, "totalRows");
		if (!totals.isEmpty()) {
			try {
				total = Math.max(rowCount, Integer.parseInt(AdtXml.text(totals.get(0))));
			} catch (NumberFormatException e) {
				// keep the number of rows read
			}
		}
		return new TableData(columns, rows, total);
	}

	/** Activates objects; returns the activation messages (empty on success). */
	public List<Message> activate(List<AdtObjectRef> objects, CancelToken cancel) throws IOException {
		List<Message> msgs = activateOnce(objects, objects, cancel);
		if (objects.size() > 1 && onlyEd064(msgs)) {
			// SAP's batch activation sometimes fails with ED064 alone; one by one the same objects activate
			List<Message> out = new ArrayList<>();
			for (AdtObjectRef o : objects) {
				out.addAll(activateOnce(List.of(o), objects, cancel));
			}
			return out;
		}
		return msgs;
	}

	/**
	 * One activation with SAP's preaudit. When SAP answers with the inactive
	 * objects it wants to activate as well instead of activating, nothing is
	 * active yet; the activation is then confirmed for the given objects only,
	 * as when the developer unticks the others in Eclipse's activation dialog.
	 * The others (e.g. inactive objects of another package) stay inactive and
	 * are named in a message, so they are activated only when asked for (and
	 * pass the package check).
	 *
	 * @param requested all objects of the call; they are not reported as left
	 *                  inactive when {@code objects} is one of them activated alone
	 */
	private List<Message> activateOnce(List<AdtObjectRef> objects, List<AdtObjectRef> requested, CancelToken cancel)
			throws IOException {
		List<String> uris = new ArrayList<>();
		for (AdtObjectRef o : objects) {
			IncludeContext context = includeContext(AdtObjectRef.objectUri(o.uri()), cancel);
			uris.add(context.main() == null ? o.uri() : context.uri(AdtObjectRef.objectUri(o.uri())));
		}
		String body = activationBody(objects, uris);
		AdtResponse r = send(AdtRequest.post("/sap/bc/adt/activation?method=activate&preauditRequested=true",
				"application/xml", body, "application/xml"), cancel);
		List<Message> msgs = parseActivationMessages(r.body());
		List<AdtObjectRef> pending = parsePreaudit(r.body());
		if (pending.isEmpty() || msgs.stream().anyMatch(m -> m.severity().equals("Error"))) {
			return msgs;
		}
		List<AdtObjectRef> others = pending.stream().filter(p -> requested.stream().noneMatch(o -> sameObject(o, p)))
				.toList();
		r = send(AdtRequest.post("/sap/bc/adt/activation?method=activate&preauditRequested=false",
				"application/xml", body, "application/xml"), cancel);
		List<Message> out = new ArrayList<>(parseActivationMessages(r.body()));
		if (!others.isEmpty()) {
			out.add(new Message("Info", "SAP also listed these inactive objects, which were not activated: "
					+ String.join(", ", others.stream().map(AdtClient::label).toList())
					+ ". They may belong to other work or another package: do not activate them unless the developer "
					+ "asks for it.", "", 0));
		}
		return out;
	}

	/** @param uris the URI to send per object, a program include's with its main program as context */
	private static String activationBody(List<AdtObjectRef> objects, List<String> uris) {
		StringBuilder body = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
				.append("<adtcore:objectReferences xmlns:adtcore=\"http://www.sap.com/adt/core\">");
		for (int i = 0; i < objects.size(); i++) {
			AdtObjectRef o = objects.get(i);
			body.append("<adtcore:objectReference adtcore:uri=\"").append(AdtXml.escape(uris.get(i)))
					.append("\" adtcore:name=\"").append(AdtXml.escape(o.name().toUpperCase(Locale.ROOT)))
					.append("\"/>");
		}
		return body.append("</adtcore:objectReferences>").toString();
	}

	private static boolean sameObject(AdtObjectRef a, AdtObjectRef b) {
		String ua = AdtObjectRef.objectUri(a.uri());
		String ub = AdtObjectRef.objectUri(b.uri());
		return !ua.isEmpty() && ua.equalsIgnoreCase(ub)
				|| ua.isEmpty() && a.name().equalsIgnoreCase(b.name());
	}

	private static String label(AdtObjectRef o) {
		return o.type() == null || o.type().isBlank() ? o.name() : o.name() + " (" + o.type() + ")";
	}

	/**
	 * The objects of a preaudit answer ({@code ioc:inactiveObjects}): SAP did
	 * not activate and asks to confirm them. Entries without an object
	 * (transport rows) are skipped. Empty for an ordinary activation result.
	 */
	static List<AdtObjectRef> parsePreaudit(String xml) throws IOException {
		List<AdtObjectRef> out = new ArrayList<>();
		if (xml == null || xml.isBlank()) {
			return out;
		}
		Document doc = AdtXml.parse(xml);
		if (!"inactiveObjects".equals(doc.getDocumentElement().getLocalName())) {
			return out;
		}
		for (Element entry : AdtXml.elements(doc, "entry")) {
			for (Element object : AdtXml.elements(entry, "object")) {
				for (Element ref : AdtXml.elements(object, "ref")) {
					AdtObjectRef o = new AdtObjectRef(AdtXml.attr(ref, "uri"), AdtXml.attr(ref, "name").trim(),
							AdtXml.attr(ref, "type"), "", "");
					if (!o.name().isEmpty() && !out.contains(o)) {
						out.add(o);
					}
				}
			}
		}
		return out;
	}

	/** Whether the only errors are ED064 "no next/previous object found", SAP's batch quirk. */
	static boolean onlyEd064(List<Message> msgs) {
		List<Message> errors = msgs.stream().filter(m -> m.severity().equals("Error")).toList();
		return !errors.isEmpty() && errors.stream().allMatch(m -> {
			String t = String.valueOf(m.text()).toLowerCase(Locale.ROOT);
			return t.matches("(?s).*\\bed0?64\\b.*") || t.contains("no next") && t.contains("previous object");
		});
	}

	static List<Message> parseActivationMessages(String xml) throws IOException {
		List<Message> out = new ArrayList<>();
		if (xml == null || xml.isBlank()) {
			return out;
		}
		for (Element m : AdtXml.elements(AdtXml.parse(xml), "msg")) {
			List<Element> texts = AdtXml.elements(m, "txt");
			String text = texts.isEmpty() ? AdtXml.attr(m, "shortText") : AdtXml.text(texts.get(0));
			String href = AdtXml.attr(m, "href");
			out.add(new Message(severity(AdtXml.attr(m, "type")), text, href, lineOf(href)));
		}
		return out;
	}

	/**
	 * Creates an object without source (see {@link AdtDdic#create}). Metadata
	 * that SAP ignores on the create POST is written afterwards by the caller
	 * ({@link #writeMetadata}).
	 *
	 * @return the new object
	 */
	AdtObjectRef create(AdtDdic.CreateRequest r, String name, String packageName, String description,
			CancelToken cancel) throws IOException {
		AdtResponse resp = exchangeLegacyAware(transport, AdtRequest.post(r.collection() + r.query(), "application/*",
				r.body(), r.contentType()), cancel);
		if (resp.status() == 415 && AdtDdic.DATAELEMENT_TYPE.equals(r.contentType())) {
			// releases before data element v2
			resp = exchange(transport, AdtRequest.post(r.collection() + r.query(), "application/*", r.body(),
					AdtDdic.DATAELEMENT_TYPE_V1), cancel);
		}
		if (!resp.ok()) {
			throw new AdtException(resp.status(), "Could not create " + name.toUpperCase(Locale.ROOT) + ": "
					+ AdtErrors.message(resp));
		}
		String upper = name.trim().toUpperCase(Locale.ROOT);
		return new AdtObjectRef(r.objectUri(), upper, r.type(), packageName == null ? "" : packageName, description);
	}

	/**
	 * Deletes an object: lock, DELETE, all in one stateful session (the lock
	 * ends with the deletion).
	 *
	 * @return the transport request used, empty for local objects
	 */
	public static String delete(AdtTransport.Session session, String objectUri, String transport, CancelToken cancel)
			throws IOException {
		return withLock(session, objectUri, transport, cancel, (handle, tr) -> {
			AdtResponse r = exchange(session, AdtRequest.delete(objectUri + "?lockHandle=" + enc(handle)
					+ (tr.isBlank() ? "" : "&corrNr=" + enc(tr))), cancel);
			if (!r.ok()) {
				throw new AdtException(r.status(), "Could not delete: " + AdtErrors.message(r));
			}
		});
	}

	/** The metadata XML of an object (data element, domain, message class …). */
	public String readMetadata(String objectUri, CancelToken cancel) throws IOException {
		return readMetadata(objectUri, "application/*", cancel);
	}

	/** The metadata XML of an object whose endpoint wants its own media type in Accept. */
	public String readMetadata(String objectUri, String accept, CancelToken cancel) throws IOException {
		return send(AdtRequest.get(objectUri, accept), cancel).body();
	}

	/**
	 * Replaces the metadata XML of an object: lock, PUT, unlock.
	 *
	 * @return the transport request used, empty for local objects
	 */
	public static String writeMetadata(AdtTransport.Session session, String objectUri, String body, String contentType,
			String transport, CancelToken cancel) throws IOException {
		return withLock(session, objectUri, transport, cancel, (handle, tr) -> {
			String path = objectUri + "?lockHandle=" + enc(handle) + (tr.isBlank() ? "" : "&corrNr=" + enc(tr));
			AdtResponse put = exchange(session, putMetadata(path, body, contentType), cancel);
			if (put.status() == 415) {
				// one more try: the type SAP names (e.g. fmodules.v3+xml for function modules on some
				// releases), else for data elements the older v1
				String offered = supportedMediaType(put.body());
				String retry = offered != null ? offered
						: AdtDdic.DATAELEMENT_TYPE.equals(contentType) ? AdtDdic.DATAELEMENT_TYPE_V1 : null;
				if (retry != null && !retry.equals(contentType)) {
					put = exchange(session, putMetadata(path, body, retry), cancel);
				}
			}
			if (!put.ok()) {
				throw new AdtException(put.status(), "Could not write the metadata: " + AdtErrors.message(put));
			}
		});
	}

	/** A change of a metadata document that was read under the lock. */
	interface DocumentChange {
		String apply(String current) throws IOException;
	}

	/**
	 * Lock, read the document in the locked session, PUT the changed one,
	 * unlock: for documents where a read before the lock could miss another
	 * change (technical settings).
	 *
	 * @param readUri the GET, e.g. with {@code ?version=inactive}
	 * @return the transport request used, empty for local objects
	 */
	public static String writeLocked(AdtTransport.Session session, String objectUri, String transport,
			CancelToken cancel, DocumentChange change, String readUri, String contentType) throws IOException {
		return withLock(session, objectUri, transport, cancel, (handle, tr) -> {
			AdtResponse get = exchange(session, AdtRequest.get(readUri, contentType), cancel);
			if (!get.ok()) {
				throw new AdtException(get.status(), "Could not read before writing: " + AdtErrors.message(get));
			}
			String path = objectUri + "?lockHandle=" + enc(handle) + (tr.isBlank() ? "" : "&corrNr=" + enc(tr));
			AdtResponse put = exchange(session, putMetadata(path, change.apply(get.body()), contentType), cancel);
			if (!put.ok()) {
				throw new AdtException(put.status(), "Could not write: " + AdtErrors.message(put));
			}
		});
	}

	private static final Pattern SUPPORTED_MEDIA_TYPE = Pattern
			.compile("Supported Media Types?:\\s*(application/[\\w.+-]+)");

	/** The first media type a 415 answer names as supported, or {@code null}. */
	static String supportedMediaType(String body) {
		Matcher m = SUPPORTED_MEDIA_TYPE.matcher(body == null ? "" : body);
		return m.find() ? m.group(1) : null;
	}

	/**
	 * SAP answers 400 "Accept header missing" without an Accept header, and 406
	 * if it carries parameters such as {@code charset}, so only the media type
	 * is sent.
	 */
	private static AdtRequest putMetadata(String path, String body, String contentType) {
		int semicolon = contentType.indexOf(';');
		String accept = (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).trim();
		return AdtRequest.put(path, body, contentType).withHeader("Accept", accept);
	}
}
