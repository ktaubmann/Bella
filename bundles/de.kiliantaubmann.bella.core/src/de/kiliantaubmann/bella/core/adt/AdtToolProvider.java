package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.abap.AbapEdit;
import de.kiliantaubmann.bella.core.abap.AbapReferences;
import de.kiliantaubmann.bella.core.abap.AbapSlices;
import de.kiliantaubmann.bella.core.abap.AbapStructureScanner;
import de.kiliantaubmann.bella.core.abap.ClassSurgery;
import de.kiliantaubmann.bella.core.abap.CodeEdits;
import de.kiliantaubmann.bella.core.abap.TextDeltas;
import de.kiliantaubmann.bella.core.conventions.NamingRules;
import de.kiliantaubmann.bella.core.lint.AbapLint;
import de.kiliantaubmann.bella.core.tools.Capability;
import de.kiliantaubmann.bella.core.tools.ToolProvider;
import de.kiliantaubmann.bella.core.tools.ToolRegistry;
import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.tools.ToolSpec;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;
import de.kiliantaubmann.bella.core.util.LineDiff;
import de.kiliantaubmann.bella.core.util.Log;

/**
 * Bella's own SAP tools, executed through the developer's ADT logon. No
 * extra server or credentials are needed.
 */
public final class AdtToolProvider implements ToolProvider {

	private final AdtBackend backend;
	private final Supplier<String> defaultDestination;
	private final Supplier<String> writePackages;
	private final Function<String, String> atcVariants;
	private final Supplier<NamingRules> naming;
	/** Development package and transport request of the chat; {@code null} binds nothing. */
	private final DevScope scope;
	private final SourceCache cache = new SourceCache();
	/** Inactive objects per destination, kept briefly so a turn with many reads asks once. */
	private final Map<String, Inactive> inactive = new ConcurrentHashMap<>();

	private record Inactive(long readAt, List<String> names) {
	}

	/** How long the inactive-objects list is reused; writes and activations clear it at once. */
	static final long INACTIVE_TTL_MILLIS = 30_000;

	/** Pauses before asking where-used again when it found no users of an object to delete. */
	long[] whereUsedRetryMillis = { 1_000, 2_000 };

	/**
	 * @param defaultDestination destination of the active editor, used when the
	 *                           model does not name a system; may return {@code null}
	 */
	public AdtToolProvider(AdtBackend backend, Supplier<String> defaultDestination) {
		this(backend, defaultDestination, () -> "");
	}

	/**
	 * @param writePackages packages the tools may write to, create in and
	 *                      activate in, e.g. {@code $TMP, Z*, Y*}; empty allows all
	 */
	public AdtToolProvider(AdtBackend backend, Supplier<String> defaultDestination, Supplier<String> writePackages) {
		this(backend, defaultDestination, writePackages, d -> "");
	}

	/**
	 * @param atcVariants ATC check variant per destination id; empty for the
	 *                    system default
	 */
	public AdtToolProvider(AdtBackend backend, Supplier<String> defaultDestination, Supplier<String> writePackages,
			Function<String, String> atcVariants) {
		this(backend, defaultDestination, writePackages, atcVariants, () -> NamingRules.NONE);
	}

	/**
	 * @param naming the project's naming rules, checked with Bella's style check
	 *               on the code a write or create saves
	 */
	public AdtToolProvider(AdtBackend backend, Supplier<String> defaultDestination, Supplier<String> writePackages,
			Function<String, String> atcVariants, Supplier<NamingRules> naming) {
		this(backend, defaultDestination, writePackages, atcVariants, naming, null);
	}

	/**
	 * @param scope the chat's development package and transport request:
	 *              customer objects of other packages are ignored, writes need
	 *              the package and the request the developer chose
	 */
	public AdtToolProvider(AdtBackend backend, Supplier<String> defaultDestination, Supplier<String> writePackages,
			Function<String, String> atcVariants, Supplier<NamingRules> naming, DevScope scope) {
		this.scope = scope;
		this.backend = backend;
		this.defaultDestination = defaultDestination;
		this.writePackages = writePackages;
		this.atcVariants = atcVariants;
		this.naming = naming;
	}

	/** Package patterns from a comma, semicolon or space separated list; {@code *} is a wildcard. */
	static List<String> packagePatterns(String list) {
		List<String> out = new ArrayList<>();
		if (list != null) {
			for (String p : list.split("[,;\\s]+")) {
				if (!p.isBlank()) {
					out.add(p.trim().toUpperCase(Locale.ROOT));
				}
			}
		}
		return out;
	}

	static boolean packageAllowed(String pkg, List<String> patterns) {
		String p = pkg.toUpperCase(Locale.ROOT);
		for (String pattern : patterns) {
			String regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
			if (p.matches(regex)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public String id() {
		return ToolRegistry.ADT_PROVIDER_ID;
	}

	@Override
	public String displayName() {
		return "ABAP Development Tools";
	}

	// ---- schemas -------------------------------------------------------------

	private static JsonObject schema(String[] required, String... props) {
		return ToolSpec.schema(required, props);
	}

	private static final String TEXT_PART_DESC = "symbols (text symbols TEXT-nnn), selections (selection texts) or "
			+ "headings (list and column headings).";
	private static final String SYSTEM_DESC = "ABAP project / system id to use. Omit to use the system of the active editor.";
	private static final String NAME_DESC = "Object name, e.g. ZCL_SALES_ORDER.";
	private static final String SERVER_DRIVEN_DESC = "DRTY (CDS simple type or enum), DSFD (CDS scalar function), DTDC "
			+ "(CDS dynamic cache), DTSC (CDS static cache), DESD (CDS logical external schema), CSNM (CSN model), EVTB "
			+ "(RAP event binding), EVTO (RAP event object), COTA (communication target), UIAD (launchpad app descriptor "
			+ "item), APLO (application log object), SAJC/SAJT (application job catalog entry/template), RONT/NONT (SAP "
			+ "object type and node type; activate the RONT before its root NONT), SMBC (business configuration "
			+ "maintenance object; the source is checked against SAP's schema), TABL/DTI "
			+ "(secondary index TABLE~ID; AFF JSON with uniqueIndex and indexFields; package of its table)";
	private static final String TYPE_DESC = "Object type: CLAS, INTF, PROG, INCL, FUGR (function group), FUNC (function module), TABL (table or structure), TABL/DTT (technical settings of a table), TABL/DTI (secondary index, named TABLE~ID), DTEL, DOMA, TTYP, MSAG, DDLS, BDEF, SRVD, VIEW (classic DDIC view), ENQU (lock object), TRAN (transaction), ENHO (enhancement implementation), ENHS (enhancement spot), SKTD (knowledge transfer document), AUTH (authorization field), FEATURE_TOGGLE, SOBJ (BOR object type; 'method' reads one method's program), SOD1 (API package) and SOD2 (API package assignment; 'include' ord reads its ORD document, specs its resource definitions) on premise, and from SAP_BASIS 8.16 (some 7.58) " + SERVER_DRIVEN_DESC
			+ ". Omit if unknown.";
	/**
	 * The type parameter of every tool but {@code adt_read_source}: the full
	 * list is long and would be sent once per tool with every request.
	 */
	private static final String SHORT_TYPE_DESC = "Object type, e.g. CLAS, INTF, PROG, FUNC, TABL, DTEL, DDLS, BDEF; "
			+ "the parameter 'type' of adt_read_source lists all types. Omit if unknown.";

	/**
	 * Tools most chats never need. Providers with tool search load them only
	 * when the model searches for them, so their definitions cost no tokens
	 * until then; the others still send every tool.
	 */
	static final List<String> DEFERRED = List.of("adt_git", "adt_git_write", "adt_ui5", "adt_trace_control",
			"adt_http_send", "adt_format_settings", "adt_transport_manage", "adt_transport_review",
			"adt_package_manage", "adt_rap", "adt_quickfix", "adt_text_elements", "adt_write_text_elements",
			"adt_flp_manage");

	private static final String CREATE_TYPE_DESC = "CLAS, INTF, PROG, INCL, FUGR (function group), FUNC (function "
			+ "module, needs 'group'), MSAG (message class), DTEL, DOMA, TTYP, TABL/DT (table), TABL/DS (structure), "
			+ "DDLS, DCLS, DDLX, BDEF, SRVD, SRVB (service binding), ENHO (BAdI implementation), ENQU (lock object), "
			+ "SOD1 (API package; 'source' JSON with at least abbreviation), SOD2 (API package assignment; 'source' JSON "
			+ "with apiPackage and apiObject {type, name, subType, subName}), "
			+ "SKTD (knowledge transfer document of a CDS view, behavior or service definition, service binding or "
			+ "package), and from SAP_BASIS 8.16 (some 7.58) " + SERVER_DRIVEN_DESC + " with 'source' as AFF JSON "
			+ "(CDS text for DRTY, DSFD, DTDC, DTSC); SAJC needs generalInformation.className, SAJT "
			+ "generalInformation.catalogName in it.";

	/** Fields of DDIC objects, shared by adt_create_object and adt_write_metadata. */
	private static final String[] DDIC_PROPS = { "domain", "string", "DTEL: the domain it is based on.",
			"data_type", "string", "DTEL without domain, or DOMA: built-in type such as CHAR, NUMC, DEC, INT4.",
			"length", "integer", "DTEL/DOMA: length.", "decimals", "integer", "DTEL/DOMA: decimal places.",
			"output_length", "integer", "DOMA: output length (default the length).", "short_label", "string",
			"DTEL: short field label (10).", "medium_label", "string", "DTEL: medium field label (20).",
			"long_label", "string", "DTEL: long field label (40).", "heading_label", "string",
			"DTEL: column heading (55).", "search_help", "string", "DTEL: search help.", "value_table", "string",
			"DOMA: value table.", "lowercase", "boolean", "DOMA: lower case allowed.", "sign", "boolean",
			"DOMA: sign allowed.", "conversion_exit", "string", "DOMA: conversion routine, e.g. ALPHA.", "row_type",
			"string", "TTYP: row type, a built-in type (STRING, I …) or a DDIC structure.", "row_type_kind", "string",
			"TTYP: builtin or structure (default: guessed from row_type).", "service_definition", "string",
			"SRVB: the service definition.", "binding_type", "string", "SRVB: e.g. ODATA V4 UI or ODATA V2 Web API.",
			"odata_version", "string", "SRVB: V2 or V4.", "category", "string", "SRVB: 0 UI, 1 Web API.",
			"enhancement_spot", "string", "ENHO: the enhancement spot whose BAdIs are implemented; cannot change.",
			"documents_type", "string", "SKTD: type of the documented object (DDLS, BDEF, SRVD, SRVB or DEVC); the "
					+ "KTD has its name. 'source' is the Markdown.",
			"allow_rfc", "boolean", "ENQU: the lock modules may be called by RFC.", "data_class", "string",
			"TABL/DTT: data class, e.g. APPL0 (master data), APPL1 (transaction data), USER.", "size_category",
			"integer", "TABL/DTT: size category 0-9.", "logging", "boolean", "TABL/DTT: log data changes.",
			"buffering_allowed", "string", "TABL/DTT: N not allowed, A allowed but off, X on.", "buffering_type",
			"string", "TABL/DTT: \"\" none, P single records, G generic, X full.", "buffering_key_fields", "integer",
			"TABL/DTT: key fields of generic buffering.", "load_unit", "string",
			"TABL/DTT: P (page preferred), only on an activated column-store table; SAP applies it when it creates "
					+ "the database table, an existing one keeps its load unit." };

	private static String[] createProps() {
		List<String> p = new ArrayList<>(List.of(objectProps("description", "string",
				"Short description (max. 60 characters).", "package", "string",
				"Package, e.g. $TMP or ZSALES; not needed for FUNC, which belongs to the package of its group.",
				"transport", "string", "Transport request (not a task) for non-local packages.", "source", "string",
				"Optional initial source code for source-based types. For FUNC the interface goes into the FUNCTION "
						+ "statement, without the *\" comment block.",
				"group", "string", "FUNC, and INCL of a function group: the function group.", "processing_type",
				"string", "FUNC: normal (default), rfc or update.", "update_task_kind", "string",
				"FUNC with processing_type update: startImmediate, immediateStartNoRestart or startDelayed.",
				"language", "string", "Original language (2 letters); default the logon language.")));
		p.addAll(List.of(DDIC_PROPS));
		return p.toArray(String[]::new);
	}

	private static String[] metadataProps() {
		List<String> p = new ArrayList<>(List.of(objectProps("description", "string", "New short description.",
				"transport", "string", "Transport request, required for non-local objects unless already assigned.")));
		p.addAll(List.of(DDIC_PROPS));
		return p.toArray(String[]::new);
	}

	/** The array fields: MSAG messages and DOMA fixed values. */
	private static void addArrays(JsonObject schema) {
		JsonObject props = schema.getAsJsonObject("properties");
		props.add("messages", arrayOf("MSAG: messages as {number, text} (number 000-999, text up to 73 characters).",
				"number", "string", "text", "string"));
		props.add("fixed_values", arrayOf("DOMA: fixed values as {low, high, text}; replaces all fixed values.",
				"low", "string", "high", "string", "text", "string"));
		props.add("badi_implementations", arrayOf("ENHO: BAdI implementations as {name, badi, implementing_class, "
				+ "filter, short_text, active, default}; 'filter' e.g. COUNTRY = 'DE' OR COUNTRY = 'AT' (\"\" removes "
				+ "it). Changing adds or replaces them by name; fields left out keep their value.", "name", "string",
				"badi", "string", "implementing_class", "string", "filter", "string", "short_text", "string", "active",
				"boolean", "default", "boolean"));
		props.add("tables", arrayOf("ENQU: the tables as {table, lock_mode}, the primary table first; lock_mode E "
				+ "(exclusive), S (shared), X (exclusive, not cumulative) or \"\" (no lock, only the link). A change "
				+ "of the tables needs 'lock_parameters'.", "table", "string", "lock_mode", "string"));
		props.add("lock_parameters", arrayOf("ENQU: lock parameters as {name, table, field, wanted}; wanted=false "
				+ "leaves a field out of ENQUEUE_. On create SAP derives them from the keys when left out.", "name",
				"string", "table", "string", "field", "string", "wanted", "boolean"));
	}

	private static JsonObject arrayOf(String description, String... itemProps) {
		JsonObject a = new JsonObject();
		a.addProperty("type", "array");
		a.addProperty("description", description);
		JsonObject item = new JsonObject();
		item.addProperty("type", "object");
		JsonObject ip = new JsonObject();
		for (int i = 0; i + 1 < itemProps.length; i += 2) {
			JsonObject f = new JsonObject();
			f.addProperty("type", itemProps[i + 1]);
			ip.add(itemProps[i], f);
		}
		item.add("properties", ip);
		a.add("items", item);
		return a;
	}

	/** 'package' and 'include_subpackages' of the tools that also run over a package. */
	private static final String[] PACKAGE_PROPS = { "package", "string",
			"Instead of 'name': run over the objects of this package.", "include_subpackages", "boolean",
			"With 'package': also the objects of its subpackages (default false)." };

	private static JsonObject tableSchema() {
		JsonObject sc = schema(new String[0], "action", "string", "rows (default), long_text or application_log.",
				"table", "string", "Table or CDS view, e.g. MARA or T000.", "columns", "string",
				"Comma separated columns, default all, e.g. matnr, mtart.", "where", "string",
				"ABAP SQL condition without WHERE, e.g. mtart = 'FERT' AND ersda >= '20240101'.", "sql",
				"string", "Instead of table/columns/where: a complete ABAP SQL SELECT statement.", "max_rows",
				"integer", "Default 100, at most " + TABLE_MAX_ROWS + ".", "mode", "string",
				"long_text: discover, read or search.", "object", "string",
				"long_text discover: text object, e.g. TEXT (SO10) or VBBK; never guess it.", "name_prefix", "string",
				"long_text discover: start of the text name; blanks count.", "id", "string",
				"long_text discover: text ID, e.g. ST.", "language", "string",
				"long_text discover: one-character SAP language key, e.g. E or D.", "phrase", "string",
				"long_text search: text to find.", "log_number", "string",
				"application_log: the 20-digit log number.", "offset", "integer",
				"application_log: first message (default 0).", "severities", "string",
				"application_log: only messages of these types, comma-separated from A (abort), E, W, I, S, e.g. A,E.",
				"system", "string", SYSTEM_DESC);
		sc.getAsJsonObject("properties").add("keys", arrayOf("long_text read and search: exact keys from discover, "
				+ "as {object, name, id, language}.", "object", "string", "name", "string", "id", "string", "language",
				"string"));
		return sc;
	}

	private static String[] withPackage(String... extra) {
		List<String> p = new ArrayList<>(List.of(PACKAGE_PROPS));
		p.addAll(List.of(extra));
		return p.toArray(String[]::new);
	}

	private static String[] objectProps(String... extra) {
		List<String> p = new ArrayList<>(List.of("name", "string", NAME_DESC, "type", "string", SHORT_TYPE_DESC, "system",
				"string", SYSTEM_DESC));
		p.addAll(List.of(extra));
		return p.toArray(String[]::new);
	}

	@Override
	public List<ToolSpec> listTools() {
		List<ToolSpec> t = new ArrayList<>();
		if (scope != null) {
			t.add(ToolSpec.of("adt_dev_package",
					"The development package of this chat and the transport request for its changes. Customer "
							+ "objects (Z*, Y*) are used only from this package; objects of other packages are "
							+ "ignored unless the developer allows reading their package (where it can, Bella asks when you "
							+ "read one that the task needs; never changed), and every write needs the package. 'get' "
							+ "(default) shows both. 'set' records "
							+ "what the developer answered: 'package' (not when the chat works on an editor object, "
							+ "whose package it is) and/or 'transport', one of the developer's own open requests. "
							+ "Ask the developer first; never choose a package or request yourself.",
					schema(new String[0], "action", "string", "get (default) or set.", "package", "string",
							"set: the package the developer named.", "transport", "string",
							"set: the transport request the developer named (a request, not a task).", "system",
							"string", SYSTEM_DESC),
					null, ToolSpec.Kind.READ));
		}
		t.add(ToolSpec.of("adt_list_systems",
				"List the ABAP projects (SAP systems) in the workspace, whether they are logged on, and their release "
						+ "(SAP_BASIS) or whether they are ABAP Cloud systems. Check it before writing code that depends on the release. "
						+ "The logon state does not test the network connection.",
				schema(new String[0]), null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_search_objects",
				"Search repository objects by name pattern (wildcard *), e.g. ZCL_SALES*; returns name, type, package "
						+ "and description. Use a specific pattern: Z* or Y* alone is refused, a system has thousands "
						+ "of customer objects; to see what a package holds, give 'package'. A cut list says so. "
						+ "With 'search_in' 'source' it searches the text of ABAP sources instead "
						+ "(e.g. a literal, a field or a statement) and returns the objects with their matching lines; "
						+ "narrow it with 'package' and 'type'. With 'search_in' 'tadir' it looks up exact names (comma "
						+ "separated in 'query') both through ADT and in the object directory TADIR, and names objects "
						+ "only one of them knows (e.g. a TADIR entry left by an aborted create).",
				schema(new String[] { "query" }, "query", "string",
						"Name pattern with * as wildcard, with search_in 'source' the text to find, with 'tadir' "
								+ "exact names separated by commas.", "search_in",
						"string", "names (default), source or tadir.", "type", "string",
						"Optional object type filter, e.g. CLAS.", "package", "string",
						"Only objects of this package.", "max_results", "integer",
						"Default 50 (objects).", "system", "string", SYSTEM_DESC),
				Capability.SEARCH, ToolSpec.Kind.READ));
		JsonObject readSchema = schema(new String[] { "name" }, objectProps("include", "string",
				"Class include: main, definitions, implementations, macros, testclasses. For a table: indexes lists its "
						+ "secondary indexes. For a service binding (SRVB): service_info gives per service version the "
						+ "publication state, URL and entity sets with navigations.", "method", "string",
				"Only this method: its declaration and METHOD … ENDMETHOD, e.g. GET_ITEMS or ZIF_X~SAVE.", "grep",
				"string", "Only lines matching this regex (case-insensitive), with line numbers and 2 lines of context.",
				"version", "string",
				"auto (default: newest saved version, with a note if it is not activated), active or inactive."));
		readSchema.getAsJsonObject("properties").getAsJsonObject("type").addProperty("description", TYPE_DESC);
		t.add(ToolSpec.of("adt_read_source",
				"Read the saved source or definition of a repository object: classes, interfaces, programs, CDS views, function modules, "
						+ "DDIC tables and structures (fields and types), data elements, domains (incl. fixed values), table types, message classes, "
						+ "classic DDIC views (VIEW), lock objects (ENQU), technical settings of tables (TABL/DTT), transactions (TRAN), enhancement implementations (ENHO; BAdI "
						+ "implementations as the JSON adt_write_metadata takes), enhancement spots (ENHS: BAdIs, their "
						+ "interfaces and filters) "
						+ "and knowledge transfer documents (SKTD, the documented purpose of an object, as Markdown). "
						+ "For classes, 'include' selects main (default), definitions, implementations, macros or testclasses. "
						+ "To save tokens, read one method with 'method' or only matching lines with 'grep' instead of the whole source.",
				readSchema, Capability.READ_SOURCE, ToolSpec.Kind.READ));
		JsonObject contextSchema = schema(new String[0], "name", "string",
				"Object whose used objects should be looked up, e.g. ZCL_SALES_ORDER.", "type", "string",
				"Type of 'name'. Without 'name' it applies to every entry of 'names', e.g. DOMA for the domains "
						+ "instead of the data elements of the same name; look up names of other types in a second "
						+ "call. " + SHORT_TYPE_DESC,
				"source", "string", "ABAP code whose used objects should be looked up (e.g. code you are about to change).",
				"system", "string", SYSTEM_DESC);
		JsonObject names = new JsonObject();
		names.addProperty("type", "array");
		names.addProperty("description", "Object names to look up directly, e.g. [\"MARA\", \"BAPI_USER_GET_DETAIL\"].");
		JsonObject nameItem = new JsonObject();
		nameItem.addProperty("type", "string");
		names.add("items", nameItem);
		contextSchema.getAsJsonObject("properties").add("names", names);
		t.add(ToolSpec.of("adt_context",
				"Definitions of the objects a piece of code uses, in one call: public section of classes, interfaces, "
						+ "table and structure fields, CDS views, function module signatures, data elements and table types. "
						+ "Give 'name' (an object), 'source' (code) and/or 'names'. Call before writing code that uses tables, "
						+ "structures, classes or function modules, so you use real field names and signatures.",
				contextSchema, null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_syntax_check",
				"Syntax check of an object. Pass 'source' to check code that is not saved yet (e.g. a proposed change) without writing it.",
				schema(new String[] { "name" }, objectProps("source", "string", "Optional full source to check instead of the saved version.")),
				Capability.SYNTAX_CHECK, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_run_unit_tests",
				"Run the ABAP Unit tests of an object ('name') or of all classes, programs and function groups of a "
						+ "package ('package', with 'include_subpackages' also its subpackages) and report failures. "
						+ "A package run can take minutes; use it to check a whole development, not after every change. "
						+ "'format' 'junit' runs the harmless tests through SAP's CI API and returns a pass/fail verdict "
						+ "and, with 'include_report', SAP's JUnit XML, e.g. for a pipeline.",
				schema(new String[0], objectProps(withPackage("format", "string",
						"junit for the CI API and a JUnit report; omit for the usual result.", "include_report",
						"boolean", "format junit: add the JUnit XML (default false)."))),
				Capability.UNIT_TEST, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_atc_check",
				"Run ATC (ABAP Test Cockpit) checks on an object ('name') or on all objects of a package ('package', "
						+ "with 'include_subpackages' also its subpackages) and list the findings by priority. ATC checks the "
						+ "active version: activate first (or activate with run_atc, which runs ATC after a successful activation). "
						+ "A package run can take minutes.",
				schema(new String[0], objectProps(withPackage("check_variant", "string",
						"ATC check variant; omit for the one set in Bella's preferences, else the system default.",
						"format", "string", "checkstyle: run over 'package' through SAP's ATC CI API with a pass/fail "
								+ "verdict; omit for the usual result.",
						"fail_on", "string", "format checkstyle: error (default), warning or info.", "include_report",
						"boolean", "format checkstyle: add the Checkstyle XML (default false)."))),
				Capability.ATC, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_quickfix",
				"SAP's quick fixes (Ctrl+1 in ADT) for a syntax or ATC finding. action 'list' shows the fixes for a "
						+ "line (and column, if known); 'preview' runs one fix ('proposal': its number or uri from the list) "
						+ "and returns the changed code without saving it. Apply the result with adt_write_source.",
				schema(new String[] { "name", "line" }, objectProps("action", "string", "list (default) or preview.",
						"line", "integer", "Line of the finding (from 1).", "column", "integer",
						"Column of the finding (from 0); omit to try the tokens of the line.", "include", "string",
						"Class include, default main.", "proposal", "string",
						"preview: number of the fix in the list (1, 2 …) or its uri.")),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_format",
				"SAP's pretty printer with the system's settings. action 'format' (default) returns 'source' (or the "
						+ "saved source of 'name') formatted, without saving it; 'get_settings' shows indentation and "
						+ "keyword case.",
				schema(new String[0], objectProps("action", "string", "format (default) or get_settings.", "source",
						"string", "Code to format.", "include", "string", "Class include, default main.")),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_format_settings",
				"Change the pretty printer settings for everybody on the system (indentation, keyword case). Bella "
						+ "always asks first.",
				schema(new String[] { "indentation", "style" }, "indentation", "boolean", "Indent code.", "style",
						"string", "keywordUpper, keywordLower, keywordAuto or none.", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_object_info",
				"More about one object, read only. action 'api_state': release state of an SAP object (C0 extend, C1 "
						+ "use in cloud and key user apps, C2 remote API …) and its successor, before using it in ABAP "
						+ "Cloud or clean core code; 'versions': version history of the source; 'version_source': the "
						+ "source of one version ('version': its number); 'diff': unified diff between two versions, "
						+ "'from' (default active) and 'to' (default inactive), each active, inactive or a number from "
						+ "'versions', e.g. to see the saved changes that are not activated yet; 'variants': variants "
						+ "of a program.",
				schema(new String[] { "name", "action" }, objectProps("action", "string",
						"api_state, versions, version_source, diff or variants.", "version", "string",
						"version_source: version number from 'versions'.", "from", "string",
						"diff: old side, active (default), inactive or a version number.", "to", "string",
						"diff: new side, inactive (default), active or a version number.", "include", "string",
						"Class include for versions and diff, default main.")),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_navigate",
				"Code navigation, read only. 'definition': where the symbol at line/column is defined; 'references': "
						+ "where-used list of the object (without line), or the uses of the symbol at line/column; 'completion': ADT's code "
						+ "completion at line/column; 'hierarchy': superclass, interfaces and subclasses of a class; "
						+ "'impact': what a CDS view (DDLS) reads and associates and what uses it (CDS views, behavior "
						+ "and service definitions, bindings, access controls, metadata extensions, ABAP code), before "
						+ "changing it; 'structure': includes and append structures of a table or structure (TABL); "
						+ "'extensions': the appends SAP's enhancement relation lists for a table or structure (also "
						+ "appends with only value helps or foreign keys), or the behavior definitions that extend a "
						+ "behavior definition (BDEF), each checked in its source. "
						+ "Lines count from 1, columns from 0.",
				schema(new String[] { "name", "action" }, objectProps("action", "string",
						"definition, references, completion, hierarchy, impact, structure or extensions.", "include_indirect",
						"boolean", "impact: also uses through other objects (default false).", "appends", "boolean",
						"structure: also look for append structures (default true).", "line", "integer", "Line (from 1).",
						"column", "integer", "Column (from 0).", "include", "string", "Class include, default main.",
						"source", "string", "Unsaved source to navigate in; default the saved source.")),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_text_elements",
				"Read the text pool of a program, class or function group: text symbols (TEXT-001), selection texts "
						+ "(labels of PARAMETERS and SELECT-OPTIONS) or list headings.",
				schema(new String[] { "name", "part" }, objectProps("part", "string", TEXT_PART_DESC)), null,
				ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_transports",
				"Transport requests, read only (releasing is not possible). 'list' (default): requests of a user with "
						+ "tasks and number of objects ('user', 'status' D modifiable or R released). 'for_object': which "
						+ "request a change of object 'name' needs: whether its package records changes, the request it "
						+ "is locked in and the developer's open requests that fit; use it before writing a non-local "
						+ "object ('package' and 'create' true for a new object). 'history': the requests an object was "
						+ "changed in, from its version history. 'layers' / 'targets': transport layers and targets.",
				schema(new String[0], objectProps("action", "string", "list (default), for_object, history, layers or targets.",
						"user", "string", "list: owner; default the logged-on user, '*' for all users.", "status", "string",
						"list: D modifiable (default) or R released.", "package", "string",
						"for_object: package, needed when the object does not exist yet.", "create", "boolean",
						"for_object: true if the object is about to be created.", "include", "string",
						"history: class include, default main.")),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_transport_review",
				"Everything needed to review a transport request, read only: header, tasks, objects, per source the diff "
						+ "against the version before the request, syntax check, ATC and ABAP Unit results, objects that are "
						+ "not activated, and customer objects the changed code uses that are missing, inactive or held in "
						+ "another open request. With 'object' only that object's complete diff.",
				schema(new String[] { "request" }, "request", "string", "Transport request number, e.g. DEVK900123.",
						"object", "string", "Only this object of the request, with its whole diff.", "checks", "boolean",
						"Run syntax check, ATC and ABAP Unit (default true).", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_table_contents",
				"Read rows of a database table or CDS view (data preview, like SE16 or ADT's SQL console). Give 'table' with "
						+ "optional 'columns' and 'where', or a complete ABAP SQL SELECT in 'sql' (joins, aggregates). "
						+ "Read only. Use it to understand data or to check what a program wrote. 'action' "
						+ "'long_text' reads saved SAPscript long texts (SO10, READ_TEXT): 'mode' 'discover' lists texts "
						+ "of 'object' (e.g. TEXT) whose name starts with 'name_prefix' (optional 'id', 'language', "
						+ "'max_rows' up to 50); 'read' returns the lines of up to 25 exact 'keys'; 'search' finds "
						+ "'phrase' (case-sensitive) in them. 'action' 'application_log' reads one saved application log "
						+ "(SLG1) by its 20-digit 'log_number', 'max_rows' up to 100 messages from 'offset', optionally "
						+ "only the 'severities' given (e.g. A,E for errors).",
				tableSchema(), Capability.TABLE_CONTENTS, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_flp_manage",
				"Change the Fiori launchpad customizing (page builder, client-wide); Bella always asks first. "
						+ "'create_catalog' ('catalog' id, 'title'), 'create_group' ('group' id, 'title'), "
						+ "'create_tile' (a static app launcher in 'catalog': 'title', 'semantic_object', "
						+ "'semantic_action', optional 'icon', 'url', 'subtitle', 'info', 'tile_id'), "
						+ "'add_tile_to_group' ('group', 'catalog', 'tile_instance_id' from adt_ui5 'flp_tiles'), "
						+ "'delete_catalog' ('catalog'). Read with adt_ui5 'flp_catalogs', 'flp_groups', 'flp_tiles'.",
				schema(new String[] { "action" }, "action", "string", "See above.", "catalog", "string",
						"Catalog id, e.g. ZSALES (with or without X-SAP-UI2-CATALOGPAGE:).", "group", "string",
						"Group id.", "title", "string", "Title.", "semantic_object", "string",
						"create_tile: semantic object, e.g. SalesOrder.", "semantic_action", "string",
						"create_tile: action, e.g. display.", "icon", "string", "create_tile: e.g. sap-icon://sales-order.",
						"url", "string", "create_tile: target URL.", "subtitle", "string", "create_tile: subtitle.",
						"info", "string", "create_tile: info text.", "tile_id", "string",
						"create_tile: id inside the tile configuration (default generated).", "tile_instance_id",
						"string", "add_tile_to_group: instanceId of the tile in its catalog.", "system", "string",
						SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_write_source",
				"Replace the complete source of an object (main source or a class include), with 'method' only the body of one method, "
						+ "or with 'old_text' and 'new_text' one exact piece of the current source. "
						+ "Works for ABAP (classes, interfaces, programs, includes, function modules) and for CDS views (DDLS), "
						+ "access controls (DCLS), metadata extensions (DDLX), behavior definitions (BDEF) and service definitions (SRVD), "
						+ "and the Markdown of knowledge transfer documents (SKTD; with several documented nodes each part "
						+ "under its \"## <node id>\" heading, as adt_read_source shows them), and the AFF JSON or CDS "
						+ "source of the newer object types (DRTY, DSFD, DTDC, EVTB, APLO …). If the object is open in the developer's editor, the code is written into the editor instead and not saved. Otherwise it is saved (not activated) in the SAP system. "
						+ "ABAP main sources are checked by SAP before saving; a write that adds syntax errors is refused.",
				schema(new String[] { "name" }, objectProps("source", "string",
						"Complete new source code, or with 'method' the new method body.", "method", "string",
						"Replace only the body of this method (between METHOD and ENDMETHOD).", "old_text", "string",
						"Instead of 'source': exact text of the current source to replace (with its indentation); it "
								+ "must occur exactly once, so add surrounding lines if needed. Saves tokens for small "
								+ "changes in programs, includes, tables and structures.",
						"new_text", "string", "With 'old_text': its replacement; empty deletes it.",
						"include", "string", "Class include, default main.", "transport", "string",
						"Transport request, required for non-local objects unless already assigned.", "allow_errors",
						"boolean", "Save even though the new source adds syntax errors; only for an intended step.")),
				Capability.WRITE_SOURCE, ToolSpec.Kind.WRITE));
		JsonObject createSchema = schema(new String[0], createProps());
		addArrays(createSchema);
		createSchema.getAsJsonObject("properties").getAsJsonObject("type").addProperty("description", CREATE_TYPE_DESC);
		JsonObject batch = new JsonObject();
		batch.addProperty("type", "array");
		batch.addProperty("description", "Instead of one object: up to " + MAX_BATCH + " objects that depend on "
				+ "each other, created in this order, each with the fields of a single create (name, type, "
				+ "description, source …). 'package', 'transport', 'language' and 'system' given outside apply to "
				+ "every entry that has none.");
		JsonObject batchItem = new JsonObject();
		batchItem.addProperty("type", "object");
		batch.add("items", batchItem);
		createSchema.getAsJsonObject("properties").add("objects", batch);
		JsonObject activateAll = new JsonObject();
		activateAll.addProperty("type", "boolean");
		activateAll.addProperty("description", "With 'objects': activate all of them together at the end "
				+ "(default true), so objects that need each other activate in one run.");
		createSchema.getAsJsonObject("properties").add("activate", activateAll);
		t.add(ToolSpec.of("adt_create_object",
				"Create a new object ('name', 'type', 'description'), optionally with initial source; does not "
						+ "activate. Types: " + CREATE_TYPE_DESC
						+ " Message classes take 'messages', data elements 'domain' or 'data_type' and labels, domains "
						+ "'data_type' and 'length', table types 'row_type', service bindings 'service_definition', "
						+ "BAdI implementations (ENHO) 'enhancement_spot' and 'badi_implementations' (read the spot "
						+ "with adt_read_source type ENHS for its BAdIs, interfaces and filters; the implementing "
						+ "classes go first in the same 'objects'), lock objects (ENQU) 'tables'. "
						+ "Objects that depend on each other (domain and data element, table and its CDS view, a RAP "
						+ "stack) go together in 'objects' and are activated together at the end.",
				createSchema, Capability.CREATE_OBJECT, ToolSpec.Kind.WRITE));
		JsonObject metadataSchema = schema(new String[] { "name", "type" }, metadataProps());
		addArrays(metadataSchema);
		JsonObject remove = new JsonObject();
		remove.addProperty("type", "array");
		remove.addProperty("description", "MSAG: numbers of messages to delete. Some systems keep them; Bella "
				+ "checks and reports messages that are still there.");
		JsonObject str = new JsonObject();
		str.addProperty("type", "string");
		remove.add("items", str);
		metadataSchema.getAsJsonObject("properties").add("remove_numbers", remove);
		JsonObject removeImpl = new JsonObject();
		removeImpl.addProperty("type", "array");
		removeImpl.addProperty("description", "ENHO: names of BAdI implementations to delete.");
		removeImpl.add("items", str);
		metadataSchema.getAsJsonObject("properties").add("remove_implementations", removeImpl);
		t.add(ToolSpec.of("adt_write_metadata",
				"Change the metadata of a data element (DTEL), domain (DOMA), table type (TTYP), lock object (ENQU), "
						+ "the technical settings of a table (TABL/DTT, 'name' is the table), the messages of a message "
						+ "class (MSAG) or the BAdI implementations of an enhancement implementation (ENHO). "
						+ "Only the given fields change; Bella reads the object first and keeps everything else. "
						+ "Message classes: 'messages' adds or replaces messages by number, 'remove_numbers' deletes "
						+ "some. ENHO: 'badi_implementations' adds or changes implementations by name, "
						+ "'remove_implementations' deletes some. Does not activate (message classes need no activation).",
				metadataSchema, null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_edit_code",
				"Targeted change of a class, program or include that keeps the rest of the source. Classes: "
						+ "'add_method' ('source': the METHODS clause, 'visibility'; adds an empty implementation), "
						+ "'edit_method_signature' ('method', 'source': the new METHODS clause), 'edit_class_definition' "
						+ "('source': CLASS … DEFINITION … ENDCLASS.), 'change_method_visibility' ('method', 'visibility'; "
						+ "keeps the body), 'delete_method' ('method'). Programs and includes: 'edit_unit' ('unit', "
						+ "'source': the whole FORM or MODULE), 'add_unit' ('source'). Write method bodies with "
						+ "adt_write_source 'method'. Bella refuses a change that adds syntax errors. Like "
						+ "adt_write_source, open objects are changed in the editor only.",
				schema(new String[] { "name", "action" }, objectProps("action", "string",
						String.join(", ", CodeEdits.ACTIONS) + ".", "method", "string", "Method name.", "source",
						"string", "METHODS clause, class definition or FORM/MODULE, depending on the action.",
						"visibility", "string", "public (default), protected or private.", "unit", "string",
						"edit_unit: name of the FORM or MODULE.", "transport", "string",
						"Transport request, required for non-local objects unless already assigned.")),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_delete_object",
				"Delete an object from the SAP system. Bella checks the where-used list first and refuses while "
						+ "other objects use it, unless 'force' is true; it always asks the developer.",
				schema(new String[] { "name", "type" }, objectProps("transport", "string",
						"Transport request for non-local objects.", "force", "boolean",
						"Delete even though other objects use it.")),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_diagnose",
				"Runtime diagnostics, read only: 'short_dumps' (ST22; the newest dumps, by default the developer's "
						+ "own, 'user' '*' for all; with 'id' one dump in full with its source position), 'system_messages' (SM02), 'gateway_errors' (/IWFND/ERROR_LOG; with "
						+ "'id' one error in detail), 'traces' (ABAP profiler traces; with 'id' and 'part' hitlist, "
						+ "statements or db_accesses one analysis), 'trace_requests' (armed traces), 'sql_trace_state' "
						+ "(ST05), 'sql_trace_directory', 'authorization_trace' (STUSERTRACE; 'user', 'auth_object', "
						+ "'only_failures'), 'atc_variants' ('filter'), 'odata_request' (experimental; GET of an OData service to test "
						+ "it: 'url' host-relative, e.g. /sap/opu/odata/sap/<SRV>/$metadata or <EntitySet>?$top=5&$format=json, "
						+ "encode blanks as %20; returns status, answer and the sap-statistics timing split with a verdict "
						+ "where the time goes), 'cds_testcases' ('name' a CDS view; SAP's suggested ABAP Unit test cases, "
						+ "from SAP_BASIS 8.16), 'cds_sql' ('name'; the native SQL CREATE statements of a CDS view), "
						+ "'inactive_objects' (the developer's saved but not activated objects with their requests), "
						+ "'components' (installed software components with release and support package).",
				schema(new String[] { "action" }, "action", "string", "One of the actions above.", "name", "string",
						"cds_testcases, cds_sql: the CDS view.", "id", "string",
						"Entry id from a list.", "part", "string", "traces: hitlist (default), statements or db_accesses.",
						"user", "string", "User filter.", "auth_object", "string", "authorization_trace: object, e.g. S_TCODE.",
						"only_failures", "boolean", "authorization_trace: only failed checks.", "filter", "string",
						"atc_variants: name pattern, e.g. Z*.", "max_results", "integer", "Default 50.", "url", "string",
						"odata_request: host-relative OData path with query.", "headers", "object",
						"odata_request: extra request headers, e.g. {\"Accept\": \"application/xml\"}.", "system", "string",
						SYSTEM_DESC),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_http_send",
				"Experimental. Send a changing HTTP request (POST, PUT, PATCH, DELETE) to a service of the SAP system to test it, e.g. "
						+ "create an OData entity or call a REST handler; Bella always asks first. Runs with the "
						+ "developer's ADT logon in one session and fetches the CSRF token itself (from the service "
						+ "root for OData; for other services from 'token_url' if the service asks for one). 'url' is host-relative "
						+ "(/sap/opu/odata/…, /sap/bc/rest/…, own ICF nodes; not /sap/bc/adt). Only when the developer "
						+ "asks for it; read with adt_diagnose 'odata_request'.",
				schema(new String[] { "method", "url" }, "method", "string", "POST, PUT, PATCH or DELETE.", "url",
						"string", "Host-relative path with query; encode blanks as %20.", "headers", "object",
						"Extra request headers, e.g. {\"If-Match\": \"*\"}; not Authorization, Cookie or x-csrf-token.",
						"body", "string", "Request body.", "content_type", "string",
						"Content type of the body; default application/json.", "token_url", "string",
						"Non-OData services: a path of the same service whose GET is harmless, to fetch the CSRF token "
								+ "from; Bella never sends a GET to 'url' for it.",
						"system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_trace_control",
				"Start or stop traces; Bella always asks first. 'trace_start' arms an ABAP profiler trace for the next "
						+ "execution ('process_type' http, dialog, batch, rfc or any; 'object_type' url, transaction, "
						+ "report, functionmodule or any; 'user', 'sql_trace', 'max_executions', 'expires_hours'); "
						+ "'trace_cancel' removes an armed trace ('id' from trace_requests); 'set_sql_trace' switches "
						+ "ST05 on or off ('on', optional 'user'). Read the result with adt_diagnose.",
				schema(new String[] { "action" }, "action", "string", "trace_start, trace_cancel or set_sql_trace.",
						"id", "string", "trace_cancel: trace request id.", "process_type", "string", "trace_start.",
						"object_type", "string", "trace_start.", "user", "string", "User to trace; default the developer.",
						"sql_trace", "boolean", "trace_start: record database accesses too (default true).",
						"max_executions", "integer", "trace_start: default 1.", "expires_hours", "integer",
						"trace_start: default 24.", "on", "boolean", "set_sql_trace: on or off.", "system", "string",
						SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_transport_manage",
				"Change transport requests; Bella always asks first, and releasing stays impossible. 'create' a "
						+ "workbench request ('description', optional 'package', 'transport_layer' or 'target') or with "
						+ "'request_type' W a customizing request ('description', optional 'target'); "
						+ "'reassign' to another 'owner' ('with_tasks'); 'delete' ('with_tasks'); 'remove_object' from a "
						+ "request ('pgmid', 'object_type', 'object_name', e.g. R3TR CLAS ZCL_X). Transport layers and "
						+ "targets: adt_transports 'layers' or 'targets'.",
				schema(new String[] { "action" }, "action", "string", "create, reassign, delete or remove_object.",
						"request", "string", "Transport request number.", "description", "string", "create.", "package",
						"string", "create: package whose route the request follows.", "transport_layer", "string",
						"create.", "target", "string", "create: transport target.", "request_type", "string",
						"create: K workbench (default) or W customizing.", "owner", "string", "reassign.",
						"with_tasks", "boolean", "reassign/delete: the open tasks too.", "pgmid", "string",
						"remove_object, e.g. R3TR.", "object_type", "string", "remove_object, e.g. CLAS.", "object_name",
						"string", "remove_object.", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_package_manage",
				"'create' a package ('name', 'description', 'super_package', 'software_component', "
						+ "'transport_layer', 'package_type' development/structure/main, 'transport') or 'delete' one "
						+ "(always asks). Bound to the allowed packages.",
				schema(new String[] { "action", "name" }, "action", "string", "create or delete.", "name", "string",
						"Package name.", "description", "string", "create.", "super_package", "string", "create.",
						"software_component", "string", "create: default LOCAL.", "transport_layer", "string", "create.",
						"package_type", "string", "create: development (default), structure or main.", "transport",
						"string", "Transport request.", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_git",
				"Git repositories of the system, read only. provider 'abapgit' (default; abapGit's ADT backend): "
						+ "'repos', 'check' ('repo': key or package). provider 'gcts': 'repos', 'system', 'branches', "
						+ "'history', 'objects' ('repo': repository id).",
				schema(new String[] { "action" }, "action", "string", "See above.", "provider", "string",
						"abapgit (default) or gcts.", "repo", "string", "Repository key, id or package.", "limit",
						"integer", "history: default 20.", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_git_write",
				"abapGit through ADT; Bella always asks first and passes no Git credentials. 'clone' a repository "
						+ "into a package ('url', 'package', 'branch', 'transport'); 'pull' ('repo', 'transport'); "
						+ "'switch_branch' ('repo', 'branch', 'create'); 'push' the changed objects ('repo', 'comment', "
						+ "'author_name', 'author_email', optional 'objects').",
				schema(new String[] { "action" }, "action", "string", "clone, pull, switch_branch or push.", "repo",
						"string", "Repository key or package.", "url", "string", "clone: HTTPS URL.", "package", "string",
						"clone: target package.", "branch", "string", "Branch.", "create", "boolean",
						"switch_branch: create the branch.", "transport", "string", "Transport request.", "comment",
						"string", "push: commit message.", "author_name", "string", "push.", "author_email", "string",
						"push.", "objects", "string", "push: comma separated object names; default all changed.",
						"system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_rap",
				"RAP helpers. 'generate_handlers': adds the handler classes and methods a behavior definition needs "
						+ "(actions, determinations, validations, features, authorization) to a behavior pool's local "
						+ "types, like Eclipse's Generate Behavior Implementation ('name': the behavior pool class, "
						+ "optional 'bdef', 'dry_run'). 'publish_srvb' / 'unpublish_srvb' a service binding ('name'). "
						+ "'generate_service' runs SAP's RAP service generator on a database table ('name') and creates "
						+ "the whole stack (CDS views, behavior definition and pool, service definition and binding, for "
						+ "'generator' ui also draft table and metadata extension) in 'package' (from SAP_BASIS 7.58): "
						+ "always first with 'dry_run' true and show the developer the planned objects; rename them with "
						+ "'changes' (JSON with only the keys of the dry run's input to change).",
				schema(new String[] { "action", "name" }, "action", "string",
						"generate_handlers, publish_srvb, unpublish_srvb or generate_service.", "name", "string",
						"Behavior pool class, service binding, or for generate_service the database table.", "bdef", "string",
						"generate_handlers: behavior definition; default from FOR BEHAVIOR OF.", "dry_run", "boolean",
						"generate_handlers: show the include without saving; generate_service: check and list the "
								+ "planned objects without creating them.",
						"generator", "string", "generate_service: ui (OData UI service) or webapi (OData Web API service).",
						"package", "string", "generate_service: target package (default the development package).",
						"changes", "string", "generate_service: renames as JSON, e.g. "
								+ "{\"businessService\":{\"serviceBinding\":{\"name\":\"ZUI_TRAVEL_O4\"}}}.",
						"transport", "string", "Transport request.",
						"system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.WRITE));
		t.add(ToolSpec.of("adt_ui5",
				"UI5 and Fiori, read only. 'apps' lists BSP/UI5 apps ('filter'); 'files' lists a folder of an app "
						+ "('app', 'path'); 'file' reads a file; 'deploy_info' shows package and description of an app; "
						+ "'flp_catalogs', 'flp_groups', 'flp_tiles' ('catalog') read the launchpad customizing.",
				schema(new String[] { "action" }, "action", "string", "See above.", "app", "string", "BSP application.",
						"path", "string", "Path inside the app, e.g. webapp/manifest.json.", "filter", "string",
						"apps: name filter.", "catalog", "string", "flp_tiles: catalog id.", "system", "string", SYSTEM_DESC),
				null, ToolSpec.Kind.READ));
		t.add(ToolSpec.of("adt_write_text_elements",
				"Replace one part of the text pool of a program (PROG), class (CLAS, symbols only) or function group "
						+ "(FUGR). Use it for the text symbols behind TEXT-nnn and for the selection texts of PARAMETERS "
						+ "and SELECT-OPTIONS, instead of literals or %_..._%_APP_% in code. Selection texts stick only "
						+ "for fields of the active program, so activate the program first. Read the part first with "
						+ "adt_text_elements and keep the other entries. Saved directly in the SAP system and activated "
						+ "right away; when the object is open in the editor with unsaved changes, the developer "
						+ "saves first. Symbols without a @MaxLength "
						+ "line get one with room for translations.",
				schema(new String[] { "name", "type", "part", "texts" }, objectProps("part", "string", TEXT_PART_DESC,
						"texts", "string", "The complete new part, one entry per line. symbols: 001=Text, optionally "
								+ "preceded by a line @MaxLength:40 (else Bella adds one). selections: P_NAME=Text (name "
								+ "of the parameter or select-option, text up to 30 characters). headings: "
								+ "listHeader=Title, columnHeader_1=Column titles.",
						"transport", "string", "Transport request, required for non-local objects unless already assigned.")),
				null, ToolSpec.Kind.WRITE));
		JsonObject activateSchema = schema(new String[] { "objects" }, "system", "string", SYSTEM_DESC,
				"run_unit_tests", "boolean", "After a successful activation run the ABAP Unit tests of the activated "
						+ "classes, programs and function groups and add the result (default false).",
				"run_atc", "boolean", "After a successful activation run ATC on the activated objects and add the "
						+ "findings (default false). Set it on the last activation of a task, not on every one.");
		JsonObject objects = new JsonObject();
		objects.addProperty("type", "array");
		objects.addProperty("description", "Objects to activate together.");
		JsonObject item = schema(new String[] { "name" }, "name", "string", NAME_DESC, "type", "string", SHORT_TYPE_DESC);
		objects.add("items", item);
		activateSchema.getAsJsonObject("properties").add("objects", objects);
		t.add(ToolSpec.of("adt_activate", "Activate one or more objects in the SAP system.", activateSchema,
				Capability.ACTIVATE, ToolSpec.Kind.WRITE));
		return t.stream().map(spec -> DEFERRED.contains(spec.name()) ? spec.asDeferred() : spec).toList();
	}

	// ---- execution -------------------------------------------------------------

	@Override
	public Optional<String> refuse(String name, JsonObject in, CancelToken cancel) {
		if (name.equals("adt_rap") && "generate_service".equals(action(in))) {
			// the generator creates new objects in 'package': checked as a create there, never by the table's package
			JsonObject create = new JsonObject();
			create.addProperty("name", Json.str(in, "name") == null ? "" : Json.str(in, "name"));
			create.addProperty("type", "DDLS");
			for (String key : List.of("package", "transport", "system")) {
				if (in.has(key)) {
					create.add(key, in.get(key));
				}
			}
			Optional<String> refused = refuse("adt_create_object", create, cancel);
			for (String key : List.of("package", "transport")) {
				if (create.has(key)) {
					in.add(key, create.get(key)); // the development package and request filled in
				}
			}
			return refused;
		}
		if (name.equals("adt_create_object") && Json.arr(in, "objects") != null) {
			// every entry passes the checks of a single create; their fills (package, transport) stay in the entry
			List<JsonObject> items;
			try {
				items = batchItems(in);
			} catch (IllegalArgumentException e) {
				return Optional.of(e.getMessage());
			}
			JsonArray checked = new JsonArray();
			for (JsonObject item : items) {
				Optional<String> refused = refuse(name, item, cancel);
				if (refused.isPresent()) {
					return Optional.of(Json.str(item, "name") + ": " + refused.get() + " Nothing was created.");
				}
				checked.add(item);
			}
			in.add("objects", checked);
			return Optional.empty();
		}
		if (scope != null) {
			Optional<String> outside = scopeRefusal(name, in, cancel);
			if (outside.isPresent()) {
				return outside;
			}
		}
		List<String> patterns = packagePatterns(writePackages.get());
		if (patterns.isEmpty() || !WRITES.contains(name)) {
			return Optional.empty();
		}
		try {
			String group = Json.str(in, "group");
			boolean inGroup = group != null && !group.isBlank()
					&& List.of("FUNC", "INCL").contains(AdtDdic.normalizeType(Json.str(in, "type")));
			if (name.equals("adt_package_manage")) {
				// the package itself must be one Bella may write to
				String pkg = Json.str(in, "name") == null ? "" : Json.str(in, "name").trim().toUpperCase(Locale.ROOT);
				return checkPackage(pkg, pkg, patterns);
			}
			if (name.equals("adt_create_object") && "TABL/DTI".equals(AdtDdic.normalizeType(Json.str(in, "type")))) {
				return checkPackage(Json.str(in, "name"), client(system(in)).packageOf(
						AdtTableIndex.tableUri(Json.str(in, "name")), cancel), patterns);
			}
			if (name.equals("adt_create_object") && !inGroup) {
				String pkg = Json.str(in, "package");
				return checkPackage(Json.str(in, "name"), pkg == null ? "" : pkg.trim(), patterns);
			}
			AdtClient c = client(system(in));
			if (name.equals("adt_create_object")) {
				// a function module or group include belongs to the package of its group
				return checkPackage(Json.str(in, "name"), c.packageOf(AdtDdic.groupUri(group), cancel), patterns);
			}
			List<JsonObject> objects = new ArrayList<>();
			if (name.equals("adt_activate")) {
				JsonArray arr = Json.arr(in, "objects");
				if (arr != null) {
					arr.forEach(e -> objects.add(e.getAsJsonObject()));
				}
			} else {
				objects.add(in);
			}
			for (JsonObject o : objects) {
				String objectName = Json.str(o, "name").trim();
				Optional<String> refused = checkPackage(objectName.toUpperCase(Locale.ROOT),
						objectPackage(c, objectName, Json.str(o, "type"), cancel), patterns);
				if (refused.isPresent()) {
					return refused;
				}
			}
			return Optional.empty();
		} catch (IOException | RuntimeException e) {
			return Optional.of("Could not check the package before writing: " + e.getMessage());
		}
	}

	/** Package of an object (upper case, empty if unknown); a text pool counts as its program or class. */
	private static String objectPackage(AdtClient c, String name, String type, CancelToken cancel) throws IOException {
		AdtObjectRef ref = c.resolve(name, type, cancel);
		if (AdtClient.TEXT_POOL.equals(ref.type())) {
			String[] owner = AdtClient.textPoolOwnerOfUri(ref.uri());
			ref = new AdtObjectRef(AdtObjectRef.uriFor(owner[1], owner[0]), owner[1], owner[0], "", "");
		}
		if (ref.uri().startsWith(AdtTableSettings.COLLECTION + "/")) {
			// the settings name no package; they belong to their table
			return c.packageOf(AdtTableSettings.tableUri(ref.uri()), cancel);
		}
		AdtServerDriven.Type sdo = AdtServerDriven.ofUri(ref.uri());
		if (sdo != null) {
			// the package reference comes only with the type's own media type
			return AdtClient.parsePackage(c.readMetadata(ref.uri(), sdo.metadataType(), cancel));
		}
		if (AdtApiCatalog.typeOfUri(ref.uri()) != null) {
			return AdtClient.parsePackage(c.readMetadata(ref.uri(), AdtApiCatalog.BLUES_V1, cancel));
		}
		return ref.packageName().isEmpty() ? c.packageOf(ref.uri(), cancel) : ref.packageName().toUpperCase(Locale.ROOT);
	}

	/** Tools that change objects and are bound to the allowed packages. */
	private static final List<String> WRITES = List.of("adt_write_source", "adt_create_object", "adt_activate",
			"adt_write_text_elements", "adt_write_metadata", "adt_edit_code", "adt_delete_object", "adt_package_manage",
			"adt_rap");

	private static Optional<String> checkPackage(String object, String pkg, List<String> patterns) {
		if (pkg.isEmpty()) {
			return Optional.of("The package of " + object + " could not be determined, so Bella does not write to it. "
					+ "Allowed packages: " + String.join(", ", patterns) + ".");
		}
		if (packageAllowed(pkg, patterns)) {
			return Optional.empty();
		}
		return Optional.of(object + " is in package " + pkg.toUpperCase(Locale.ROOT)
				+ ", where Bella may not write, create or activate (allowed: " + String.join(", ", patterns)
				+ "; Preferences → Bella → SAP-Tools & ARC-1). Do not retry; tell the developer.");
	}

	// ---- development package -----------------------------------------------------

	/** Tools whose 'name' is a repository object they read. */
	private static final List<String> READS_OBJECT = List.of("adt_read_source", "adt_context", "adt_syntax_check",
			"adt_run_unit_tests", "adt_atc_check", "adt_quickfix", "adt_format", "adt_object_info", "adt_navigate",
			"adt_text_elements", "adt_transports", "adt_diagnose");

	/** Writes that record their change in a transport request ('transport'). */
	private static final List<String> TRANSPORTED = List.of("adt_write_source", "adt_create_object",
			"adt_write_text_elements", "adt_write_metadata", "adt_edit_code", "adt_delete_object", "adt_rap");

	private static final String ASK_PACKAGE = "Ask the developer which package to develop in and record the answer "
			+ "with adt_dev_package 'set'; do not choose one yourself.";

	/**
	 * Keeps the call inside the development package: customer objects of other
	 * packages are not read, writes need the package and, outside local
	 * packages, the request the developer chose (filled in when missing).
	 */
	private Optional<String> scopeRefusal(String tool, JsonObject in, CancelToken cancel) {
		if (tool.equals("adt_dev_package")) {
			return Optional.empty();
		}
		boolean write = WRITES.contains(tool) && !tool.equals("adt_package_manage");
		List<JsonObject> objects = scopedObjects(tool, in, write);
		boolean transportGiven = Json.str(in, "transport") != null && !Json.str(in, "transport").isBlank();
		if (!write && objects.isEmpty() && !transportGiven) {
			return Optional.empty();
		}
		try {
			AdtSystem s = system(in);
			AdtClient c = client(s);
			if (!write && scope.readsEveryPackage(s.destinationId())) {
				objects = List.of(); // after a transport review, reading is not limited to the package
			}
			String dev = scopePackage(s, c, cancel);
			// unit tests run the object's code, so the permission to read a package does not cover them
			boolean runs = tool.equals("adt_run_unit_tests");
			if (write || !objects.isEmpty()) {
				if (dev == null && (write || runs || !scope.asksForReads())) {
					List<String> names = objects.stream().map(o -> Json.str(o, "name").trim().toUpperCase(Locale.ROOT))
							.toList();
					return Optional.of((write ? "No development package is set, so Bella does not write. "
							: String.join(", ", names) + (names.size() == 1 ? " is a customer object" : " are customer objects")
									+ "; customer objects are used only from the development package, which is not set. ")
							+ ASK_PACKAGE);
				}
				if (tool.equals("adt_create_object")) {
					Optional<String> refused = createOutside(c, in, dev, cancel);
					if (refused.isPresent()) {
						return refused;
					}
				}
				for (JsonObject o : objects) {
					String name = Json.str(o, "name").trim().toUpperCase(Locale.ROOT);
					if (name.equals(dev)) {
						continue; // the package itself
					}
					String pkg;
					try {
						pkg = objectPackage(c, name, Json.str(o, "type"), cancel);
					} catch (AdtException e) {
						if (e.status() == 404 && !write) {
							continue; // the tool says it does not exist
						}
						throw e;
					}
					if (!pkg.equals(dev)
							&& (write || runs || !scope.mayRead(s.destinationId(), name, pkg, dev, cancel))) {
						return Optional.of(name + " belongs to package " + (pkg.isEmpty() ? "(unknown)" : pkg)
								+ ", outside the development package " + (dev == null ? "(not set)" : dev) + ". Bella "
								+ (write ? "changes only objects of the development package"
										: runs ? "runs unit tests only on objects of the development package"
										: scope.readRefused(s.destinationId(), pkg)
												? "may not read it: the developer did not allow reading package " + pkg
												: "ignores customer objects of other packages")
								+ ": do not use it. Do not retry; if it is needed, tell the developer.");
					}
				}
			}
			return transportRefusal(tool, in, s, c, write ? dev : null, cancel);
		} catch (IOException | RuntimeException e) {
			return Optional.of("Could not check the development package: " + e.getMessage());
		}
	}

	/** Tables and views a SELECT reads: after FROM and JOIN, also in subqueries. */
	private static final Pattern SQL_SOURCES = Pattern.compile("(?i)\\b(?:FROM|JOIN)\\s+([A-Za-z0-9_/]+)");

	/** The objects whose package counts: for writes every object, for reads the customer objects. */
	private static List<JsonObject> scopedObjects(String tool, JsonObject in, boolean write) {
		List<JsonObject> out = new ArrayList<>();
		if (tool.equals("adt_activate")) {
			JsonArray arr = Json.arr(in, "objects");
			if (arr != null) {
				arr.forEach(e -> {
					if (e.isJsonObject() && Json.str(e.getAsJsonObject(), "name") != null) {
						out.add(e.getAsJsonObject());
					}
				});
			}
		} else if (tool.equals("adt_table_contents")) {
			String sql = Json.str(in, "sql");
			List<String> tables = new ArrayList<>();
			if (sql != null && !sql.isBlank()) {
				Matcher m = SQL_SOURCES.matcher(sql);
				while (m.find()) {
					tables.add(m.group(1));
				}
			} else if (Json.str(in, "table") != null && !Json.str(in, "table").isBlank()) {
				tables.add(Json.str(in, "table").trim());
			}
			for (String table : tables) {
				JsonObject o = new JsonObject();
				o.addProperty("name", table);
				out.add(o);
			}
		} else if (tool.equals("adt_transports")) {
			String action = Json.str(in, "action");
			boolean create = in.has("create") && in.get("create").isJsonPrimitive() && in.get("create").getAsBoolean();
			if (action != null && List.of("history", "for_object").contains(action.trim().toLowerCase(Locale.ROOT))
					&& !create && Json.str(in, "name") != null) {
				out.add(in);
			}
		} else if ((write && !tool.equals("adt_create_object")) || READS_OBJECT.contains(tool)) {
			String name = Json.str(in, "name");
			if (name != null && !name.isBlank()) {
				out.add(in);
			}
		}
		return write ? out : out.stream().filter(o -> DevScope.customer(Json.str(o, "name"))).toList();
	}

	/** New objects go into the development package; it is filled in when the call names none. */
	private static Optional<String> createOutside(AdtClient c, JsonObject in, String dev, CancelToken cancel)
			throws IOException {
		String group = Json.str(in, "group");
		String target;
		if (group != null && !group.isBlank()
				&& List.of("FUNC", "INCL").contains(AdtDdic.normalizeType(Json.str(in, "type")))) {
			target = c.packageOf(AdtDdic.groupUri(group), cancel);
		} else if ("TABL/DTI".equals(AdtDdic.normalizeType(Json.str(in, "type")))) {
			target = c.packageOf(AdtTableIndex.tableUri(Json.str(in, "name")), cancel);
		} else {
			String pkg = Json.str(in, "package");
			if (pkg == null || pkg.isBlank()) {
				in.addProperty("package", dev);
				return Optional.empty();
			}
			target = pkg.trim().toUpperCase(Locale.ROOT);
		}
		return target.equals(dev) ? Optional.empty()
				: Optional.of("Bella creates objects only in the development package " + dev + ", not in "
						+ (target.isEmpty() ? "an unknown package" : target)
						+ ". To develop in another package, the developer starts a new chat.");
	}

	/**
	 * Only the request the developer chose: a different one is refused, a
	 * missing one filled in; writes to a non-local package need it.
	 *
	 * @param writePackage package written to, {@code null} for other calls
	 */
	private Optional<String> transportRefusal(String tool, JsonObject in, AdtSystem s, AdtClient c,
			String writePackage, CancelToken cancel) throws IOException {
		String given = Json.str(in, "transport");
		boolean hasGiven = given != null && !given.isBlank();
		boolean needed = writePackage != null && TRANSPORTED.contains(tool) && !DevScope.local(writePackage);
		if (!hasGiven && !needed) {
			return Optional.empty();
		}
		String chosen = scope.transport(s.destinationId());
		if (chosen == null && hasGiven && creatingFirstPackage(tool, in, s)) {
			// a new package can be the development package only once it exists; its request is checked here and
			// both are recorded after the creation
			return ownOpenRequest(c, s, given.trim().toUpperCase(Locale.ROOT), cancel).map(Refusal::forModel);
		}
		if (chosen == null) {
			return Optional.of("The developer has not named a transport request yet. Ask them which of their own "
					+ "open requests to use (adt_transports lists them) and record it with adt_dev_package 'set' "
					+ "'transport'. Never pick a request yourself and never use another user's request.");
		}
		if (hasGiven && !given.trim().equalsIgnoreCase(chosen)) {
			return Optional.of("The developer chose transport request " + chosen + "; use it, not "
					+ given.trim().toUpperCase(Locale.ROOT) + ". Only the developer changes it.");
		}
		if (!hasGiven && TRANSPORTED.contains(tool)) {
			in.addProperty("transport", chosen);
		}
		return Optional.empty();
	}

	/** Creating a package in a chat that has no development package on this system yet. */
	private boolean creatingFirstPackage(String tool, JsonObject in, AdtSystem s) {
		AdtEditorObject editor = scope.editorObject();
		return tool.equals("adt_package_manage") && action(in).equals("create")
				&& (editor == null || !editor.destinationId().equals(s.destinationId()))
				&& scope.developerPackage(s.destinationId()) == null;
	}

	/**
	 * Why a package or request is refused: {@code fact} for the developer and
	 * the model, {@code hint} only for the model.
	 */
	private record Refusal(String fact, String hint) {

		String forModel() {
			return hint.isEmpty() ? fact : fact + " " + hint;
		}
	}

	/** Refuses a request that does not exist, is released or belongs to another user. */
	private static Optional<Refusal> ownOpenRequest(AdtClient c, AdtSystem s, String id, CancelToken cancel)
			throws IOException {
		Optional<AdtTransportRequest> request = c.transport(id, cancel);
		if (request.isEmpty()) {
			return Optional.of(new Refusal("There is no transport request " + id + " (a task does not count; give "
					+ "its request).", "Ask the developer again."));
		}
		if (!request.get().owner().equalsIgnoreCase(s.user())) {
			return Optional.of(new Refusal(id + " belongs to " + request.get().owner().toUpperCase(Locale.ROOT)
					+ "; Bella only uses the developer's own requests.", "Ask the developer for one of theirs."));
		}
		if (request.get().released()) {
			return Optional.of(new Refusal(id + " is released.", "Ask the developer for an open request."));
		}
		String type = request.get().type();
		if (type.isEmpty()) {
			// the single request does not name its type: the developer's list does, through its categories
			type = c.transports(s.user(), "D", cancel).stream().filter(t -> t.id().equalsIgnoreCase(id))
					.map(AdtTransportRequest::type).findFirst().orElse("");
			if (type.isEmpty()) {
				Log.warn("adt", "Transport request " + id + ": SAP names no type; taken as a workbench request");
			}
		}
		if (!type.isEmpty() && !type.equalsIgnoreCase("K")) {
			return Optional.of(new Refusal(id + " is not a workbench request; repository objects go into workbench "
					+ "requests.", "Ask the developer for a workbench request."));
		}
		return Optional.empty();
	}

	/** The development package on this system (upper case), {@code null} if not known yet. */
	private String scopePackage(AdtSystem s, AdtClient c, CancelToken cancel) throws IOException {
		String own = editorPackage(s, c, cancel);
		// an editor object whose package SAP does not name leaves the choice to the developer
		return own != null ? own : scope.developerPackage(s.destinationId());
	}

	/**
	 * The package of the chat's editor object on this system, {@code null}
	 * when there is none or SAP names none. The answer is kept, also an empty
	 * one, so the chat window does not ask SAP on every focus.
	 */
	private String editorPackage(AdtSystem s, AdtClient c, CancelToken cancel) throws IOException {
		AdtEditorObject editor = scope.editorObject();
		if (editor == null || !editor.destinationId().equals(s.destinationId())) {
			return null;
		}
		String pkg = scope.editorPackage(editor);
		if (pkg == null) {
			pkg = c.packageOf(editor.uri(), cancel);
			scope.editorPackage(editor, pkg);
		}
		return pkg.isEmpty() ? null : pkg.toUpperCase(Locale.ROOT);
	}

	/** Objects may be used: SAP's always, customer objects only from the development package. */
	private Predicate<AdtObjectRef> scopeFilter(AdtSystem s, AdtClient c, CancelToken cancel) throws IOException {
		return scopeFilter(s, c, true, cancel);
	}

	/** @param reads whether the objects are only read; otherwise the packages allowed for reading do not count */
	private Predicate<AdtObjectRef> scopeFilter(AdtSystem s, AdtClient c, boolean reads, CancelToken cancel)
			throws IOException {
		return scope == null || scope.readsEveryPackage(s.destinationId()) ? r -> true
				: AdtContext.inPackage(c, scopePackage(s, c, cancel),
						reads ? scope.readPackages(s.destinationId()) : Set.of(), cancel);
	}

	/**
	 * Records package and/or request the developer named (blank or {@code null}
	 * leaves a value): the package must exist and must not differ from an
	 * editor object's, the request must be one of the developer's own open ones.
	 */
	private Optional<Refusal> recordChoice(AdtSystem s, AdtClient c, String pkg, String tr, CancelToken cancel)
			throws IOException {
		AdtEditorObject editor = scope.editorObject();
		String own = editorPackage(s, c, cancel);
		if (pkg != null && !pkg.isBlank()) {
			String wanted = pkg.trim().toUpperCase(Locale.ROOT);
			if (own != null) {
				if (!wanted.equals(own)) {
					return Optional.of(new Refusal("The chat works on " + editor.name() + " from the editor, so the "
							+ "development package is " + own + " and stays so. For another package start a new "
							+ "chat without editor context.", ""));
				}
			} else {
				try {
					c.packageOf(AdtManage.packageUri(wanted), cancel);
				} catch (AdtException e) {
					if (e.status() == 404) {
						return Optional.of(new Refusal("Package " + wanted + " does not exist in " + s.label() + ".",
								"Ask the developer again."));
					}
					throw e;
				}
				scope.developerPackage(s.destinationId(), wanted);
			}
		}
		if (tr != null && !tr.isBlank()) {
			String dev = scopePackage(s, c, cancel);
			if (dev == null) {
				return Optional.of(new Refusal("Set the package first.", ASK_PACKAGE));
			}
			if (DevScope.local(dev)) {
				return Optional.of(new Refusal(dev + " is a local package; its objects need no transport request.", ""));
			}
			String id = tr.trim().toUpperCase(Locale.ROOT);
			Optional<Refusal> refused = ownOpenRequest(c, s, id, cancel);
			if (refused.isPresent()) {
				return refused;
			}
			scope.transport(s.destinationId(), id);
		}
		return Optional.empty();
	}

	private ToolResult devPackage(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String action = Json.str(in, "action");
		action = action == null || action.isBlank() ? "get" : action.trim().toLowerCase(Locale.ROOT);
		AdtEditorObject editor = scope.editorObject();
		boolean fromEditor = editorPackage(s, c, cancel) != null;
		if (action.equals("set")) {
			String pkg = Json.str(in, "package");
			String tr = Json.str(in, "transport");
			if ((pkg == null || pkg.isBlank()) && (tr == null || tr.isBlank())) {
				return ToolResult.error("Give 'package' and/or 'transport', as the developer named them.");
			}
			Optional<Refusal> refused = recordChoice(s, c, pkg, tr, cancel);
			if (refused.isPresent()) {
				return ToolResult.error(refused.get().forModel());
			}
		} else if (!action.equals("get")) {
			return ToolResult.error("Unknown action " + action + "; use get or set.");
		}
		String dev = scopePackage(s, c, cancel);
		StringBuilder sb = new StringBuilder();
		if (dev == null) {
			sb.append("No development package yet. ").append(ASK_PACKAGE);
		} else {
			sb.append("Development package ").append(dev)
					.append(fromEditor ? " (of " + editor.name() + " in the editor)" : " (named by the developer)")
					.append(scope.readsEveryPackage(s.destinationId())
							? ". Customer objects of other packages may be read (transport review), not changed.\n"
							: ". Customer objects of other packages are ignored"
									+ (scope.readPackages(s.destinationId()).isEmpty() ? ""
											: ", except reading in the packages the developer allowed: "
													+ String.join(", ", new TreeSet<>(scope.readPackages(s.destinationId()))))
									+ (scope.asksForReads() ? "; reading one the task needs asks the developer" : "")
									+ ".\n");
			String tr = scope.transport(s.destinationId());
			if (DevScope.local(dev)) {
				sb.append("Local package: no transport request needed.");
			} else if (tr == null) {
				sb.append("No transport request yet: before the first change ask the developer which of their own "
						+ "open requests to use, then set it here.");
			} else {
				sb.append("Transport request ").append(tr).append(", chosen by the developer; writes use it.");
			}
		}
		boolean bound = s.destinationId().equals(scope.destination());
		sb.append(sb.charAt(sb.length() - 1) == '\n' ? "" : "\n").append("System: ").append(s.label())
				.append(bound ? " (the chat's system; tools without 'system' use it)." : ".");
		return ToolResult.ok(sb.toString());
	}

	// ---- development package in the chat window -------------------------------------

	/**
	 * Package and request of the chat as the chat window shows them.
	 *
	 * @param destination  destination of the system the chat works on
	 * @param system       its label
	 * @param pkg          development package, {@code null} while none is set
	 * @param editorObject the editor object whose package it is, {@code null}
	 *                     when the developer named the package
	 * @param transport    transport request, {@code null} while none is set
	 */
	public record Scope(String destination, String system, String pkg, String editorObject, String transport) {

		/** A local package needs no transport request. */
		public boolean local() {
			return DevScope.local(pkg);
		}
	}

	/** The chat's package and request on the system it is bound to (else the default one). */
	public Scope scope(CancelToken cancel) throws IOException {
		AdtSystem s = system(scopeSystem());
		AdtClient c = client(s);
		String own = editorPackage(s, c, cancel);
		String dev = own != null ? own : scope.developerPackage(s.destinationId());
		// the package field stays open while the editor object's package is unknown
		return new Scope(s.destinationId(), s.label(), dev, own != null ? scope.editorObject().name() : null,
				scope.transport(s.destinationId()));
	}

	/** The systems the chat window offers: those the developer is logged on to. */
	public List<AdtSystem> chatSystems() {
		return backend.systems().stream().filter(AdtSystem::loggedOn).toList();
	}

	/**
	 * Binds the chat to the system the developer chose in the chat window;
	 * another system than the bound one drops package and request.
	 *
	 * @return why the choice was refused, for the developer; empty when recorded
	 */
	public Optional<String> chooseSystem(String destinationId) {
		if (scope == null) {
			return Optional.of("This provider binds no development package.");
		}
		for (AdtSystem s : backend.systems()) {
			if (s.destinationId().equals(destinationId)) {
				if (!s.loggedOn()) {
					return Optional.of("Not logged on to " + s.label() + ".");
				}
				scope.system(destinationId);
				return Optional.empty();
			}
		}
		return Optional.of("Unknown system '" + destinationId + "'.");
	}

	/** Packages whose name starts with {@code prefix} (wildcards allowed), for the chat window's choice. */
	public List<AdtObjectRef> packages(String prefix, int max, CancelToken cancel) throws IOException {
		String q = prefix.trim().toUpperCase(Locale.ROOT);
		return client(system(scopeSystem())).search(q.endsWith("*") ? q : q + "*", "DEVC/K", null, max, cancel);
	}

	/** The developer's own modifiable workbench requests on the chat's system. */
	public List<AdtTransportRequest> openTransports(CancelToken cancel) throws IOException {
		AdtSystem s = system(scopeSystem());
		return client(s).transports(s.user(), "D", cancel).stream().filter(AdtTransportRequest::workbench).toList();
	}

	/**
	 * Records what the developer chose in the chat window, with the checks of
	 * adt_dev_package 'set': the package must exist and must not differ from
	 * an editor object's, the request must be one of the developer's own open
	 * ones. {@code null} leaves a value as it is.
	 *
	 * @return why the choice was refused, for the developer; empty when recorded
	 */
	public Optional<String> choose(String pkg, String transport, CancelToken cancel) {
		try {
			AdtSystem s = system(scopeSystem());
			// the developer reads only the fact, the hints are for the model
			return recordChoice(s, client(s), pkg, transport, cancel).map(Refusal::fact);
		} catch (IOException | IllegalArgumentException e) {
			return Optional.of(e.getMessage());
		}
	}

	/** Tool input naming the system the scope is bound to, empty for the default system. */
	private JsonObject scopeSystem() {
		if (scope == null) {
			throw new IllegalStateException("This provider binds no development package.");
		}
		JsonObject in = new JsonObject();
		String destination = scope.destination();
		if (destination != null) {
			in.addProperty("system", destination);
		}
		return in;
	}

	@Override
	public ToolResult call(String name, JsonObject in, CancelToken cancel) {
		try {
			return switch (name) {
			case "adt_dev_package" -> devPackage(in, cancel);
			case "adt_list_systems" -> listSystems(cancel);
			case "adt_search_objects" -> searchObjects(in, cancel);
			case "adt_read_source" -> readSource(in, cancel);
			case "adt_context" -> context(in, cancel);
			case "adt_syntax_check" -> syntaxCheck(in, cancel);
			case "adt_run_unit_tests" -> unitTests(in, cancel);
			case "adt_atc_check" -> atc(in, cancel);
			case "adt_text_elements" -> textElements(in, cancel);
			case "adt_quickfix" -> quickfix(in, cancel);
			case "adt_object_info" -> objectInfo(in, cancel);
			case "adt_navigate" -> navigate(in, cancel);
			case "adt_edit_code" -> editCode(in, cancel);
			case "adt_delete_object" -> deleteObject(in, cancel);
			case "adt_diagnose" -> diagnose(in, cancel);
			case "adt_http_send" -> httpSend(in, cancel);
			case "adt_trace_control" -> traceControl(in, cancel);
			case "adt_transport_manage" -> transportManage(in, cancel);
			case "adt_package_manage" -> packageManage(in, cancel);
			case "adt_git" -> git(in, cancel);
			case "adt_git_write" -> gitWrite(in, cancel);
			case "adt_rap" -> rap(in, cancel);
			case "adt_ui5" -> ui5(in, cancel);
			case "adt_flp_manage" -> flpManage(in, cancel);
			case "adt_format" -> format(in, cancel);
			case "adt_format_settings" -> writeSettings(in, cancel);
			case "adt_write_text_elements" -> writeTextElements(in, cancel);
			case "adt_transports" -> transports(in, cancel);
			case "adt_transport_review" -> transportReview(in, cancel);
			case "adt_table_contents" -> tableContents(in, cancel);
			case "adt_write_source" -> writeSource(in, cancel);
			case "adt_create_object" -> create(in, cancel);
			case "adt_write_metadata" -> writeMetadata(in, cancel);
			case "adt_activate" -> activate(in, cancel);
			default -> ToolResult.error("Unknown ADT tool " + name);
			};
		} catch (IOException | IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}
	}

	private ToolResult listSystems(CancelToken cancel) {
		StringBuilder sb = new StringBuilder();
		for (AdtSystem s : backend.systems()) {
			sb.append("- ").append(s.label()).append(" [destination ").append(s.destinationId()).append("]")
					.append(s.loggedOn() ? " logged on" : " NOT logged on");
			if (s.loggedOn()) {
				AdtSystemInfo.of(s.destinationId(), client(s), cancel).ifPresent(i -> sb.append(", ").append(i.describe()));
			}
			sb.append('\n');
		}
		return ToolResult.ok(sb.isEmpty() ? "No ABAP projects in the workspace." : sb.toString());
	}


	/**
	 * Picks the system: explicit argument (project, SID or destination), else
	 * the one the chat is bound to, else the active editor's.
	 */
	AdtSystem system(JsonObject in) throws IOException {
		String wanted = Json.str(in, "system");
		List<AdtSystem> systems = backend.systems();
		if (systems.isEmpty()) {
			throw new AdtException(404, "There is no ABAP project in the workspace.");
		}
		AdtSystem chosen = null;
		if (wanted != null && !wanted.isBlank()) {
			for (AdtSystem s : systems) {
				if (s.destinationId().equalsIgnoreCase(wanted) || s.projectName().equalsIgnoreCase(wanted)
						|| wanted.equalsIgnoreCase(s.systemId())) {
					chosen = s;
					break;
				}
			}
			if (chosen == null) {
				throw new AdtException(404, "Unknown system '" + wanted + "'. Use adt_list_systems.");
			}
		} else {
			String bound = scope == null ? null : scope.destination();
			String def = bound != null ? bound : defaultDestination.get();
			for (AdtSystem s : systems) {
				if (s.destinationId().equals(def)) {
					chosen = s;
				}
			}
			if (chosen == null) {
				chosen = systems.stream().filter(AdtSystem::loggedOn).findFirst().orElse(systems.get(0));
			}
		}
		if (!chosen.loggedOn()) {
			throw new AdtException(401, "Not logged on to " + chosen.label()
					+ ". Ask the developer to open the project in Eclipse and log on.");
		}
		return chosen;
	}

	private AdtClient client(AdtSystem s) {
		return new AdtClient(backend.stateless(s.destinationId()), cache, s.destinationId())
				.atcVariant(atcVariants.apply(s.destinationId()));
	}

	private AdtObjectRef resolve(AdtClient c, JsonObject in, CancelToken cancel) throws IOException {
		return c.resolve(requiredName(in), Json.str(in, "type"), cancel);
	}

	/** 'name' of the call; tools whose schema cannot require it for every action get a clear error instead of an NPE. */
	private static String requiredName(JsonObject in) throws AdtException {
		String name = Json.str(in, "name");
		if (name == null || name.isBlank()) {
			throw new AdtException(400, "Give 'name', the object, e.g. ZCL_SALES_ORDER.");
		}
		return name.trim();
	}

	private ToolResult searchObjects(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		int max = Math.max(1, Math.min(200, Json.integer(in, "max_results", 50)));
		String searchIn = Json.str(in, "search_in");
		if (searchIn != null && searchIn.trim().equalsIgnoreCase("source")) {
			return searchSource(c, in, max, scope == null || scope.readsEveryPackage(sys.destinationId()) ? Optional.empty()
					: Optional.ofNullable(scopePackage(sys, c, cancel)).or(() -> Optional.of("")),
					scope == null ? Set.of() : scope.readPackages(sys.destinationId()), cancel);
		}
		if (searchIn != null && searchIn.trim().equalsIgnoreCase("tadir")) {
			return tadirLookup(sys, c, in, max, cancel);
		}
		if (searchIn != null && !searchIn.isBlank() && !searchIn.trim().equalsIgnoreCase("names")) {
			return ToolResult.error("search_in is names, source or tadir.");
		}
		String query = Json.str(in, "query");
		String pkg = Json.str(in, "package");
		if (query == null || query.isBlank()) {
			return ToolResult.error("Give a name pattern in 'query', e.g. ZCL_SD_DELIV*.");
		}
		if ((pkg == null || pkg.isBlank()) && tooBroad(query)) {
			return ToolResult.error("'" + query.trim() + "' matches thousands of objects in an SAP system, so a "
					+ "list of the first hits says nothing. Search for the name you plan to use, or a pattern with "
					+ "its prefix (e.g. ZCL_SD_DELIV*, ZSD*DELIVER*), or give 'package'.");
		}
		// one more than shown, to tell a complete list from a cut one
		List<AdtObjectRef> refs = c.search(query, Json.str(in, "type"), pkg, max + 1, cancel);
		boolean cut = refs.size() > max;
		if (cut) {
			refs = refs.subList(0, max);
		}
		List<String> hidden = new ArrayList<>();
		List<String> hiddenIn = List.of();
		if (scope != null && !scope.readsEveryPackage(sys.destinationId())) {
			String dev = scopePackage(sys, c, cancel);
			// only the package the hit names: asking each hit's package would cost a request per hit
			List<AdtObjectRef> out = refs.stream().filter(r -> DevScope.customer(r.name())
					&& !r.name().equalsIgnoreCase(dev) && (dev == null || !r.packageName().equalsIgnoreCase(dev))
					&& !scope.readsPackage(sys.destinationId(), r.packageName())).toList();
			hidden = out.stream().map(AdtObjectRef::name).toList();
			hiddenIn = out.stream().map(AdtObjectRef::packageName).toList();
			List<String> h = hidden;
			refs = refs.stream().filter(r -> !h.contains(r.name())).toList();
		}
		String hiddenNote = hidden.isEmpty() ? ""
				: "Customer objects outside the development package, ignored (their names are taken): "
						+ String.join(", ", hidden) + "\n" + readOnRequest(sys, hiddenIn);
		if (refs.isEmpty()) {
			return ToolResult.ok(hiddenNote + "No objects found" + (hidden.isEmpty() ? "." : " in the development package."));
		}
		StringBuilder sb = new StringBuilder();
		if (cut) {
			sb.append("The first ").append(max).append(" hits; there are more, so an object missing here may still "
					+ "exist. Search with a narrower pattern, 'type' or 'package' before concluding it does not.\n");
		}
		for (AdtObjectRef r : refs) {
			sb.append(r.name()).append(" (").append(r.type()).append(')');
			if (!r.packageName().isEmpty()) {
				sb.append(" package ").append(r.packageName());
			}
			if (!r.description().isEmpty()) {
				sb.append(" – ").append(r.description());
			}
			sb.append('\n');
		}
		return ToolResult.ok(sb.append(hiddenNote).toString());
	}

	/**
	 * Exact names looked up through ADT and in TADIR, side by side; an object
	 * only one of them knows is named (ARC-1 {@code tadir_lookup} with source
	 * {@code both}). Customer objects outside the development package are
	 * left out, as in the name search; a name neither knows is reported as
	 * free.
	 */
	private ToolResult tadirLookup(AdtSystem sys, AdtClient c, JsonObject in, int max, CancelToken cancel)
			throws IOException {
		String query = Json.str(in, "query");
		List<String> names = new ArrayList<>();
		for (String n : (query == null ? "" : query).split("[,;\\s]+")) {
			String name = n.trim().toUpperCase(Locale.ROOT);
			if (!name.isEmpty() && !names.contains(name)) {
				names.add(name);
			}
		}
		if (names.isEmpty() || names.size() > 20) {
			return ToolResult.error("Give 1 to 20 exact names in 'query', separated by commas.");
		}
		if (names.stream().anyMatch(n -> !n.matches("[A-Z0-9_/$~-]{1,120}"))) {
			return ToolResult.error("Exact names only: letters, digits, _, /, $, ~ and -; no wildcards.");
		}
		String type = Json.str(in, "type");
		String baseType = type == null || type.isBlank() ? null
				: type.trim().toUpperCase(Locale.ROOT).replaceFirst("/.*", "");
		if (baseType != null && !baseType.matches("[A-Z0-9]{1,4}")) {
			return ToolResult.error("'type' is an object type such as CLAS.");
		}
		String sql = "SELECT pgmid, object, obj_name, devclass, author, srcsystem, delflag FROM tadir WHERE obj_name IN ("
				+ String.join(", ", names.stream().map(n -> "'" + n + "'").toList()) + ")"
				+ (baseType == null ? "" : " AND object = '" + baseType + "'");
		AdtClient.TableData rows = c.tableContents(sql, Math.min(TABLE_MAX_ROWS, max * names.size()), cancel);
		boolean scoped = scope != null && !scope.readsEveryPackage(sys.destinationId());
		String dev = scoped ? scopePackage(sys, c, cancel) : null;
		StringBuilder sb = new StringBuilder();
		for (String name : names) {
			List<String> adt = new ArrayList<>();
			for (AdtObjectRef r : c.search(name, type, null, max, cancel)) {
				if (r.name().equalsIgnoreCase(name)) {
					adt.add(r.type().replaceFirst("/.*", "").toUpperCase(Locale.ROOT) + " package " + r.packageName());
				}
			}
			List<String> tadir = new ArrayList<>();
			String tadirPackage = "";
			boolean deleted = false;
			for (List<String> r : rows.rows()) {
				if (r.size() >= 7 && r.get(2).trim().equalsIgnoreCase(name)) {
					tadirPackage = r.get(3).trim();
					// DELFLAG X: deleted, the entry stays until the request with the deletion is released (ARC-1 #1404)
					boolean flagged = r.get(6).trim().equalsIgnoreCase("X");
					deleted |= flagged;
					tadir.add(r.get(0).trim() + " " + r.get(1).trim() + " package " + tadirPackage + ", author "
							+ r.get(4).trim() + ", source system " + r.get(5).trim()
							+ (flagged ? ", deleted" : r.get(6).isBlank() ? "" : ", deletion flag " + r.get(6).trim()));
				}
			}
			if (adt.isEmpty() && tadir.isEmpty()) {
				// no package to compare: an unknown name is free, not an object of another package
				sb.append(name).append(": free (ADT: not found, TADIR: no entry).\n");
				continue;
			}
			String pkg = adt.isEmpty() ? tadirPackage : adt.get(0).replaceFirst(".* package ", "");
			if (scoped && DevScope.customer(name) && !(dev != null && pkg.equalsIgnoreCase(dev))
					&& !scope.readsPackage(sys.destinationId(), pkg)) {
				sb.append(name).append(": a customer object outside the development package, ignored.")
						.append(readOnRequest(sys, List.of(pkg)).isEmpty() ? "\n" : " " + readOnRequest(sys, List.of(pkg)));
				continue;
			}
			sb.append(name).append(":\n  ADT: ").append(adt.isEmpty() ? "not found" : String.join("; ", adt))
					.append("\n  TADIR: ").append(tadir.isEmpty() ? "no entry" : String.join("; ", tadir)).append('\n');
			if (adt.isEmpty() && deleted) {
				sb.append("  Deleted: TADIR keeps the entry with its deletion flag until the transport request that "
						+ "records the deletion is released. It is no leftover: do not clean it up, or the deletion is "
						+ "not transported.\n");
			} else if (adt.isEmpty() && !tadir.isEmpty()) {
				sb.append("  Only in TADIR: likely an entry left by an aborted create or delete; check it in SE03 "
						+ "before creating an object of that name.\n");
			} else if (!adt.isEmpty() && tadir.isEmpty()) {
				sb.append("  Only through ADT: the TADIR entry is missing or excluded by 'type'.\n");
			}
		}
		return ToolResult.ok(sb.toString());
	}

	/**
	 * Patterns that say almost nothing: Z*, Y*, *, ZS* … (fewer than three
	 * characters besides the wildcards).
	 */
	static boolean tooBroad(String query) {
		return query.replace("*", "").replace("?", "").strip().length() < 3;
	}

	/** Matching lines shown per object; the rest is only counted. */
	static final int SOURCE_LINES_PER_OBJECT = 5;

	/**
	 * @param dev the development package when one binds the search ("" while
	 *            unknown), empty without a scope; customer objects of other
	 *            packages are left out
	 */
	private static ToolResult searchSource(AdtClient c, JsonObject in, int max, Optional<String> dev,
			Set<String> alsoRead, CancelToken cancel) throws IOException {
		String text = Json.str(in, "query");
		if (text == null || text.isBlank()) {
			return ToolResult.error("Give the text to find in 'query'.");
		}
		String pkg = Json.str(in, "package");
		pkg = pkg == null || pkg.isBlank() ? null : pkg.trim().toUpperCase(Locale.ROOT);
		if (pkg == null && dev.isPresent() && !dev.get().isEmpty()) {
			pkg = dev.get(); // hits carry no package, so customer code is searched in the development package only
		}
		List<AdtClient.SourceHit> hits;
		try {
			hits = c.searchSource(text, Json.str(in, "type"), pkg, max, cancel);
		} catch (AdtException e) {
			return ToolResult.error(e.getMessage());
		}
		String note = "";
		// a package the developer allowed for reading is searched like the development package
		if (dev.isPresent() && !dev.get().equals(pkg) && !(pkg != null && alsoRead.contains(pkg))) {
			int all = hits.size();
			hits = hits.stream().filter(h -> !DevScope.customer(h.name())).toList();
			if (hits.size() < all) {
				note = (all - hits.size()) + " customer objects outside the development package "
						+ (dev.get().isEmpty() ? "(not set yet) " : dev.get() + " ") + "left out.\n";
			}
		}
		if (hits.isEmpty()) {
			return ToolResult.ok(note + "No source contains \"" + text + "\"" + (note.isEmpty() ? "." : " elsewhere."));
		}
		StringBuilder sb = new StringBuilder(note);
		for (AdtClient.SourceHit h : hits) {
			sb.append(h.name()).append(h.type().isEmpty() ? "" : " (" + h.type() + ")").append('\n');
			h.lines().stream().limit(SOURCE_LINES_PER_OBJECT).forEach(l -> sb.append("  ")
					.append(l.line() > 0 ? l.line() + ": " : "").append(l.text()).append('\n'));
			if (h.lines().size() > SOURCE_LINES_PER_OBJECT) {
				sb.append("  … ").append(h.lines().size() - SOURCE_LINES_PER_OBJECT)
						.append(" more lines; read them with adt_read_source 'grep'\n");
			}
		}
		if (hits.size() >= max) {
			sb.append("Stopped at ").append(max).append(" objects; narrow the search with 'package' or 'type'.\n");
		}
		return ToolResult.ok(sb.toString());
	}

	private List<String> inactiveObjects(AdtSystem s, AdtClient c, CancelToken cancel) throws IOException {
		Inactive cached = inactive.get(s.destinationId());
		long now = System.currentTimeMillis();
		if (cached != null && now - cached.readAt() < INACTIVE_TTL_MILLIS) {
			return cached.names();
		}
		List<String> names = c.inactiveObjects(cancel);
		inactive.put(s.destinationId(), new Inactive(now, names));
		return names;
	}

	private ToolResult readSource(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		if ("indexes".equalsIgnoreCase(String.valueOf(Json.str(in, "include")).trim())) {
			return ToolResult.ok(AdtTableIndex.list(c, requiredName(in), cancel));
		}
		if ("service_info".equalsIgnoreCase(String.valueOf(Json.str(in, "include")).trim())) {
			// publication state and entity sets change outside the binding's source, so this is never cached
			return ToolResult.ok(AdtServiceInfo.read(c, requiredName(in), cancel));
		}
		String catalog = AdtApiCatalog.type(Json.str(in, "type"));
		if (catalog != null) {
			String inc = Json.str(in, "include") == null ? "" : Json.str(in, "include").trim().toLowerCase(Locale.ROOT);
			if (inc.isEmpty() || inc.equals("main")) {
				return ToolResult.ok(AdtApiCatalog.read(c, catalog, requiredName(in), cancel));
			}
			if (catalog.equals("SOD2") && inc.equals("ord")) {
				return ToolResult.ok(AdtApiCatalog.ord(c, requiredName(in), cancel));
			}
			if (catalog.equals("SOD2") && (inc.equals("specs") || AdtApiCatalog.SPEC_KINDS.contains(inc))) {
				return ToolResult.ok(AdtApiCatalog.specs(c, requiredName(in), inc.equals("specs") ? null : inc, cancel));
			}
			return ToolResult.error(catalog.equals("SOD2") ? "include for SOD2 is ord, specs or one of "
					+ String.join(", ", AdtApiCatalog.SPEC_KINDS) + "." : "SOD1 has no include.");
		}
		if (List.of("SOBJ", "BOR").contains(String.valueOf(Json.str(in, "type")).trim().toUpperCase(Locale.ROOT))) {
			// no ADT service; a search for SOBJ finds maintenance objects instead
			return ToolResult.ok(AdtSpecialObjects.bor(c, requiredName(in), Json.str(in, "method"), cancel));
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		String include = Json.str(in, "include");
		boolean main = include == null || include.isBlank() || include.equalsIgnoreCase("main");
		String version = Json.str(in, "version");
		version = version == null || version.isBlank() ? "auto" : version.trim().toLowerCase(Locale.ROOT);
		if (!List.of("auto", "active", "inactive").contains(version)) {
			return ToolResult.error("Unknown version '" + version + "'; use auto, active or inactive.");
		}
		String uri = AdtObjectRef.objectUri(ref.uri());
		String src;
		if (!version.equals("auto") && !AdtClient.xmlOnly(ref.type())) {
			src = c.readSource(uri, include, version, cancel);
		} else {
			src = main ? c.readDefinition(ref, cancel) : c.readSource(uri, include, cancel);
		}
		String note = "";
		if (version.equals("auto") && !AdtClient.xmlOnly(ref.type())
				&& inactiveObjects(sys, c, cancel).contains(ref.name())) {
			note = "Note: " + ref.name() + " has saved changes that are not activated yet; this is that inactive version. "
					+ "Use version=active for the active one.\n\n";
		}
		String method = Json.str(in, "method");
		if (method != null && !method.isBlank()) {
			Optional<AbapSlices.Slice> slice = AbapSlices.method(src, ref.name(), method);
			if (slice.isEmpty()) {
				return ToolResult.error("Method " + method.toUpperCase(Locale.ROOT) + " is not implemented in "
						+ ref.name() + (main ? "" : " (" + include + ")") + ". Implemented methods: "
						+ String.join(", ", AbapSlices.methodNames(src)));
			}
			src = "Lines from " + slice.get().firstLine() + ":\n" + slice.get().text();
		}
		String grep = Json.str(in, "grep");
		if (grep != null && !grep.isBlank()) {
			src = AbapSlices.grep(src, grep, 2, GREP_MAX_LINES);
		}
		return ToolResult.ok(note + (src.isEmpty() ? "(empty source)" : src));
	}

	/** Lines a grep result returns at most. */
	static final int GREP_MAX_LINES = 200;

	private ToolResult context(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		List<AbapReferences.Reference> candidates = new ArrayList<>();
		String name = Json.str(in, "name");
		// 'type' belongs to 'name'; without one it is the type of every entry in 'names'
		String namesType = name == null || name.isBlank() ? AdtClient.searchType(Json.str(in, "type")) : null;
		JsonArray names = Json.arr(in, "names");
		if (names != null) {
			for (JsonElement e : names) {
				if (e.isJsonPrimitive() && !e.getAsString().isBlank()) {
					candidates.add(new AbapReferences.Reference(e.getAsString().trim().toUpperCase(Locale.ROOT),
							AbapReferences.Hint.ANY, namesType));
				}
			}
		}
		String self = null;
		if (name != null && !name.isBlank()) {
			AdtObjectRef ref = resolve(c, in, cancel);
			self = ref.name();
			candidates = AbapReferences.merge(candidates, AbapReferences.extract(c.readDefinition(ref, cancel)));
		}
		String source = Json.str(in, "source");
		if (source != null && !source.isBlank()) {
			candidates = AbapReferences.merge(candidates, AbapReferences.extract(source));
		}
		String own = self;
		candidates = candidates.stream().filter(r -> !r.name().equalsIgnoreCase(own)).toList();
		if (candidates.isEmpty()) {
			return ToolResult.ok("No referenced repository objects found.");
		}
		AdtContext.Result r;
		try {
			r = AdtContext.build(c, candidates, AdtContext.Limits.DEFAULT, scopeFilter(sys, c, cancel), cancel);
		} catch (CancelToken.CancelledException e) {
			return ToolResult.error("Cancelled.");
		}
		if (r.error() != null && r.isEmpty()) {
			return ToolResult.error(r.error());
		}
		if (r.isEmpty()) {
			if (!r.failed().isEmpty()) {
				return ToolResult.error("Could not read from the SAP system (this does not mean the objects are "
						+ "missing): " + String.join("; ", r.failed()));
			}
			String ignored = r.ignored().isEmpty() ? ""
					: AdtContext.IGNORED + String.join(", ", r.ignored()) + "\n" + readOnRequest(sys, null);
			if (!r.notFound().isEmpty()) {
				return ToolResult.ok(ignored + "None of these objects exist in the system: "
						+ String.join(", ", r.notFound()));
			}
			if (!ignored.isEmpty() && r.skipped().isEmpty()) {
				return ToolResult.ok(ignored);
			}
			return ToolResult.ok("Not loaded (limit reached, use adt_read_source): " + String.join(", ", r.skipped()));
		}
		String text = r.text();
		if (!r.skipped().isEmpty()) {
			text += "Not loaded (limit reached, use adt_read_source): " + String.join(", ", r.skipped()) + "\n";
		}
		if (r.error() != null) {
			text += "Loading stopped: " + r.error() + "\n";
		}
		if (!r.ignored().isEmpty()) {
			text += readOnRequest(sys, null);
		}
		return ToolResult.ok(text);
	}

	private ToolResult syntaxCheck(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		AdtObjectRef ref = resolve(c, in, cancel);
		String source = Json.str(in, "source");
		boolean inactive = source == null && inactiveObjects(sys, c, cancel).contains(ref.name());
		List<AdtClient.Message> msgs = c.syntaxCheck(AdtObjectRef.objectUri(ref.uri()), source, inactive, cancel);
		return ToolResult.ok(msgs.isEmpty() ? "No syntax errors." : format(msgs));
	}

	private ToolResult unitTests(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		Optional<ToolResult> target = packageOrName(sys, c, in, true, cancel);
		if (target.isPresent()) {
			return target.get();
		}
		if (ciFormat(in, "junit")) {
			return ToolResult.ok(AdtCi.unitTests(c, ciTarget(c, in, cancel), flag(in, "include_report", false), cancel));
		}
		String pkg = Json.str(in, "package");
		if (pkg != null && !pkg.isBlank()) {
			PackageRuns.Selection s = PackageRuns.forUnitTests(c, pkg, flag(in, "include_subpackages", false),
					scopeFilter(sys, c, false, cancel), cancel);
			return ToolResult.ok(PackageRuns.unitTests(c, s, cancel));
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		return ToolResult.ok(c.runUnitTests(AdtObjectRef.objectUri(ref.uri()), cancel));
	}

	/**
	 * Checks that a unit test or ATC call names either an object or a
	 * package, and that a customer package is the development package or,
	 * for a check that only reads, one the developer allows reading.
	 *
	 * @param runs the call runs the package's code (unit tests)
	 * @return the refusal, empty when the call may run
	 */
	private Optional<ToolResult> packageOrName(AdtSystem sys, AdtClient c, JsonObject in, boolean runs,
			CancelToken cancel) throws IOException {
		String pkg = Json.str(in, "package");
		boolean hasPackage = pkg != null && !pkg.isBlank();
		boolean hasName = Json.str(in, "name") != null && !Json.str(in, "name").isBlank();
		if (hasPackage == hasName) {
			return Optional.of(ToolResult.error("Give either 'name' (one object) or 'package' (all its objects)."));
		}
		if (hasPackage && scope != null && DevScope.customer(pkg)) {
			String dev = scopePackage(sys, c, cancel);
			String p = pkg.trim().toUpperCase(Locale.ROOT);
			if (!p.equals(dev) && !runs && scope.mayRead(sys.destinationId(), "package " + p, p, dev, cancel)) {
				return Optional.empty();
			}
			if (dev == null) {
				return Optional.of(ToolResult.error(p + " is a customer package; customer objects are used only "
						+ "from the development package, which is not set. " + ASK_PACKAGE));
			}
			if (!p.equals(dev)) {
				return Optional.of(ToolResult.error(p + " is not the development package " + dev + ". "
						+ (runs ? "Unit tests run only in the development package"
								: scope.readRefused(sys.destinationId(), p)
								? "The developer did not allow reading package " + p
								: "Bella ignores customer objects of other packages")
						+ ": do not use it. Do not retry; if it is needed, tell the developer."));
			}
		}
		return Optional.empty();
	}

	private ToolResult atc(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		Optional<ToolResult> target = packageOrName(sys, c, in, false, cancel);
		if (target.isPresent()) {
			return target.get();
		}
		if (ciFormat(in, "checkstyle")) {
			if (Json.str(in, "package") == null || Json.str(in, "package").isBlank()) {
				return ToolResult.error("SAP's ATC CI API checks packages: give 'package' instead of 'name'.");
			}
			return ToolResult.ok(AdtCi.atc(c, ciTarget(c, in, cancel), c.checkVariant(Json.str(in, "check_variant"), cancel),
					Json.str(in, "fail_on"), flag(in, "include_report", false), cancel));
		}
		String pkg = Json.str(in, "package");
		if (pkg != null && !pkg.isBlank()) {
			PackageRuns.Selection s = PackageRuns.forAtc(c, pkg, flag(in, "include_subpackages", false),
					scopeFilter(sys, c, cancel), cancel);
			return ToolResult.ok(PackageRuns.atc(c, s, Json.str(in, "check_variant"), cancel));
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		List<AdtClient.Message> msgs = c.atcCheck(AdtObjectRef.objectUri(ref.uri()), Json.str(in, "check_variant"),
				cancel);
		String note = c.atcNote().isEmpty() ? "" : c.atcNote() + "\n\n";
		return ToolResult.ok(note + (msgs.isEmpty() ? "No ATC findings." : formatAtc(msgs, false)));
	}

	/**
	 * Whether the call asks for the CI format {@code wanted}.
	 *
	 * @throws IllegalArgumentException for another format
	 */
	private static boolean ciFormat(JsonObject in, String wanted) {
		String f = Json.str(in, "format");
		if (f == null || f.isBlank()) {
			return false;
		}
		if (!f.trim().equalsIgnoreCase(wanted)) {
			throw new IllegalArgumentException("'format' is " + wanted + " or omitted.");
		}
		return true;
	}

	/** The object set of a CI run: the package (checked to exist) or the object. */
	private AdtCi.Target ciTarget(AdtClient c, JsonObject in, CancelToken cancel) throws IOException {
		String pkg = Json.str(in, "package");
		if (pkg != null && !pkg.isBlank()) {
			String p = pkg.trim().toUpperCase(Locale.ROOT);
			AdtResponse r = c.exchange(AdtRequest.get("/sap/bc/adt/packages/" + AdtClient.enc(p), "application/*"), cancel);
			if (!r.ok()) {
				throw new AdtException(r.status(), r.status() == 404 ? "There is no package " + p + "; nothing was run."
						: "Package " + p + " could not be checked: " + AdtErrors.message(r));
			}
			return new AdtCi.Target("DEVC", p, flag(in, "include_subpackages", false));
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		String type = ref.type() == null ? "" : ref.type().toUpperCase(Locale.ROOT);
		return new AdtCi.Target(type.contains("/") ? type.substring(0, type.indexOf('/')) : type,
				ref.name().toUpperCase(Locale.ROOT), false);
	}

	/** ATC findings by priority (1 = error, 2 = warning, 3 = information), with the object when several were checked. */
	static String formatAtc(List<AdtClient.Message> msgs, boolean withObject) {
		StringBuilder sb = new StringBuilder();
		for (AdtClient.Message m : msgs) {
			String priority = switch (m.severity()) {
			case "Error" -> "1";
			case "Warning" -> "2";
			default -> "3";
			};
			sb.append("Priority ").append(priority);
			if (withObject && m.uri() != null && !m.uri().isEmpty()) {
				String uri = AdtObjectRef.objectUri(m.uri());
				sb.append(' ').append(uri.substring(uri.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT));
			}
			if (m.line() > 0) {
				sb.append(" line ").append(m.line());
			}
			if (!m.include().isEmpty()) {
				sb.append(" in include ").append(m.include());
			}
			sb.append(": ").append(m.text()).append('\n');
		}
		return sb.toString();
	}

	private static final String QUICKFIX_HINT = "\nadt_quickfix lists SAP's own fixes for a finding's line.";

	/** Columns tried when the model does not know the column of a finding. */
	private static final int MAX_TOKENS_TRIED = 8;

	private ToolResult quickfix(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		AdtObjectRef ref = resolve(c, in, cancel);
		String objectUri = AdtObjectRef.objectUri(ref.uri());
		String include = Json.str(in, "include");
		String sourceUri = AdtObjectRef.sourceUri(objectUri, include);
		String source = c.readSource(objectUri, include, cancel);
		int line = Json.integer(in, "line", 0);
		String[] lines = source.replace("\r\n", "\n").split("\n", -1);
		if (line < 1 || line > lines.length) {
			return ToolResult.error("Line " + line + " is outside the source (" + lines.length + " lines).");
		}
		List<Integer> columns = new ArrayList<>();
		if (in.has("column") && in.get("column").isJsonPrimitive()) {
			columns.add(Math.max(0, Json.integer(in, "column", 0)));
		} else {
			Matcher m = Pattern.compile("\\S+").matcher(lines[line - 1]);
			while (m.find() && columns.size() < MAX_TOKENS_TRIED) {
				columns.add(m.start());
			}
		}
		List<AdtQuickfix.Proposal> proposals = List.of();
		int column = columns.isEmpty() ? 0 : columns.get(0);
		for (int col : columns) {
			proposals = AdtQuickfix.proposals(c, sourceUri, source, line, col, cancel);
			if (!proposals.isEmpty()) {
				column = col;
				break;
			}
		}
		String where = ref.name() + " line " + line + ":" + column;
		if (proposals.isEmpty()) {
			return ToolResult.ok("SAP has no quick fix for " + ref.name() + " line " + line + ".");
		}
		String action = Json.str(in, "action");
		if (action == null || action.isBlank() || action.equalsIgnoreCase("list")) {
			StringBuilder sb = new StringBuilder("Quick fixes for " + where + ":\n");
			for (int i = 0; i < proposals.size(); i++) {
				AdtQuickfix.Proposal p = proposals.get(i);
				sb.append(i + 1).append(". ").append(p.name());
				if (!p.description().isBlank() && !p.description().equals(p.name())) {
					sb.append(" (").append(p.description()).append(')');
				}
				sb.append("  [").append(p.uri()).append("]\n");
			}
			return ToolResult.ok(sb.append("Preview one with action 'preview' and 'proposal'.").toString());
		}
		if (!action.equalsIgnoreCase("preview")) {
			return ToolResult.error("Unknown action " + action + "; use list or preview.");
		}
		String wanted = Json.str(in, "proposal");
		AdtQuickfix.Proposal chosen = null;
		if (wanted != null && wanted.trim().matches("\\d+")) {
			int i = Integer.parseInt(wanted.trim());
			chosen = i >= 1 && i <= proposals.size() ? proposals.get(i - 1) : null;
		} else if (wanted != null) {
			chosen = proposals.stream().filter(p -> p.uri().equals(wanted.trim())).findFirst().orElse(null);
		}
		if (chosen == null) {
			return ToolResult.error("Give 'proposal', the number (1-" + proposals.size() + ") or uri of a quick fix.");
		}
		List<AdtQuickfix.Delta> deltas = AdtQuickfix.apply(c, chosen, sourceUri, source, line, column, cancel);
		List<TextDeltas.Delta> own = new ArrayList<>();
		List<String> others = new ArrayList<>();
		for (AdtQuickfix.Delta d : deltas) {
			if (AdtQuickfix.sameSource(d.uri(), sourceUri)) {
				own.add(d.delta());
			} else {
				others.add(AdtObjectRef.objectUri(d.uri()));
			}
		}
		StringBuilder sb = new StringBuilder("Quick fix \"" + chosen.name() + "\" for " + where + ", not saved.");
		if (!others.isEmpty()) {
			sb.append("\nIt also changes other sources, which this preview leaves out: ")
					.append(String.join(", ", others.stream().distinct().toList())).append('.');
		}
		if (own.isEmpty()) {
			return ToolResult.ok(sb.append("\nIt changes nothing in this source.").toString());
		}
		String fixed;
		try {
			fixed = TextDeltas.apply(source, own);
		} catch (IllegalArgumentException e) {
			return ToolResult.error("SAP's quick fix returned changes Bella cannot apply: " + e.getMessage());
		}
		sb.append("\n```diff\n").append(LineDiff.unified(source, fixed, "before", "after", 2).text()).append("```");
		int first = own.stream().mapToInt(TextDeltas.Delta::startLine).min().orElse(line);
		int last = own.stream().mapToInt(TextDeltas.Delta::endLine).max().orElse(line);
		// the delta lines count in the original source: check there that all changes are in one method, then take
		// that method's body from the fixed source (the first changed line is at the same place in both)
		Optional<AbapStructureScanner.Block> before = AbapStructureScanner.routineAt(source, offsetOfLine(source, first));
		Optional<AbapStructureScanner.Block> routine = AbapStructureScanner.routineAt(fixed, offsetOfLine(fixed, first));
		if (before.isPresent() && before.get().kind() == AbapStructureScanner.Kind.METHOD
				&& before.get().contains(offsetOfLine(source, last)) && routine.isPresent()
				&& routine.get().name().equalsIgnoreCase(before.get().name())) {
			return ToolResult.ok(sb.append("\nApply it with adt_write_source, 'method' ").append(routine.get().name())
					.append(", and this body:\n```abap\n").append(routine.get().body(fixed).strip()).append("\n```")
					.toString());
		}
		return ToolResult.ok(sb.append("\nApply it with adt_write_source and this complete source:\n```abap\n")
				.append(fixed).append("\n```").toString());
	}

	private static int offsetOfLine(String text, int line) {
		int offset = 0;
		for (int i = 1; i < line && offset >= 0; i++) {
			offset = text.indexOf('\n', offset) + 1;
			if (offset == 0) {
				return text.length();
			}
		}
		return offset;
	}

	private static final Pattern REPORT_NAME = Pattern.compile("[A-Z0-9_/]{1,40}");

	/**
	 * Variants of a program from VARID (and their texts from VARIT), for
	 * systems without the ADT variants resource. The name goes into the SQL,
	 * so only valid program names are accepted.
	 */
	private static ToolResult variantsFromTables(AdtClient c, AdtSystem s, AdtObjectRef ref, CancelToken cancel)
			throws IOException {
		String report = ref.name().toUpperCase(Locale.ROOT);
		if (!REPORT_NAME.matcher(report).matches()) {
			return ToolResult.error("Not a program name: " + ref.name());
		}
		AdtClient.TableData variants = c.tableContents("SELECT variant, protected, ename, edat, aename, aedat FROM varid "
				+ "WHERE report = '" + report + "' ORDER BY variant", TABLE_MAX_ROWS, cancel);
		if (variants.rows().isEmpty()) {
			return ToolResult.ok(ref.name() + " has no variants.");
		}
		AdtClient.TableData texts = c.tableContents("SELECT variant, langu, vtext FROM varit WHERE report = '" + report
				+ "' ORDER BY variant, langu", TABLE_MAX_ROWS, cancel);
		return ToolResult.ok("Variants of " + ref.name() + " (from table VARID; this system has no ADT resource for "
				+ "variants): " + formatTable(variants, s.label())
				+ (texts.rows().isEmpty() ? "" : "\n\nTexts (VARIT): " + formatTable(texts, s.label())));
	}

	private ToolResult objectInfo(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		AdtObjectRef ref = resolve(c, in, cancel);
		String objectUri = AdtObjectRef.objectUri(ref.uri());
		String action = Json.str(in, "action");
		switch (action == null ? "" : action.trim().toLowerCase(Locale.ROOT)) {
		case "api_state" -> {
			List<AdtCodeIntel.Contract> contracts = AdtCodeIntel.releaseState(c, objectUri, cancel);
			if (contracts.isEmpty()) {
				return ToolResult.ok(ref.name() + " has no release state (not released for any contract).");
			}
			StringBuilder sb = new StringBuilder("Release state of " + ref.name() + ":\n");
			for (AdtCodeIntel.Contract k : contracts) {
				sb.append("- ").append(k.contract()).append(": ")
						.append(k.stateDescription().isEmpty() ? k.state() : k.stateDescription());
				if (k.cloud() || k.keyUser()) {
					sb.append(" (").append(k.cloud() ? "ABAP Cloud" : "").append(k.cloud() && k.keyUser() ? ", " : "")
							.append(k.keyUser() ? "key user apps" : "").append(')');
				}
				if (!k.successors().isEmpty()) {
					sb.append("; successor ").append(String.join(", ", k.successors()));
				}
				sb.append('\n');
			}
			return ToolResult.ok(sb.toString());
		}
		case "versions", "version_source" -> {
			List<AdtRevisions.Revision> revisions = c.revisions(versionsUri(ref, objectUri, Json.str(in, "include")),
					cancel);
			if (revisions.isEmpty()) {
				return ToolResult.ok(ref.name() + " has no version history.");
			}
			if (action.equalsIgnoreCase("versions")) {
				StringBuilder sb = new StringBuilder("Versions of " + ref.name() + ", newest first:\n");
				for (AdtRevisions.Revision r : revisions) {
					sb.append(r.number().isEmpty() ? r.id() : r.number()).append("  ").append(r.timestamp()).append("  ")
							.append(r.author()).append(r.transport().isEmpty() ? "" : "  " + r.transport()).append('\n');
				}
				return ToolResult.ok(sb.toString());
			}
			String wanted = Json.str(in, "version");
			for (AdtRevisions.Revision r : revisions) {
				if (wanted != null && (wanted.trim().equals(r.number()) || wanted.trim().equals(r.id()))) {
					return ToolResult.ok(c.revisionText(r.uri(), cancel));
				}
			}
			return ToolResult.error("Give 'version', one of the numbers from action 'versions'.");
		}
		case "variants" -> {
			if (!ref.type().toUpperCase(Locale.ROOT).startsWith("PROG")) {
				return ToolResult.error("Only programs have variants; " + ref.name() + " is " + ref.type() + ".");
			}
			AdtResponse r = c.exchange(AdtRequest.get(objectUri + "/variants", "application/*"), cancel);
			if (r.status() == 404) {
				// some releases have no ADT resource for variants; the variant tables answer the same question
				return variantsFromTables(c, system(in), ref, cancel);
			}
			if (!r.ok()) {
				return ToolResult.error("Could not read the variants: " + AdtErrors.message(r));
			}
			String body = r.body() == null ? "" : r.body();
			return ToolResult.ok(body.isBlank() ? ref.name() + " has no variants."
					: body.length() > DUMP_TEXT_CHARS ? body.substring(0, DUMP_TEXT_CHARS) + "\n…" : body);
		}
		case "diff" -> {
			return diff(c, ref, objectUri, in, cancel);
		}
		default -> {
			return ToolResult.error("action is api_state, versions, version_source, diff or variants.");
		}
		}
	}

	/** Characters of a diff returned at most. */
	static final int MAX_DIFF_CHARS = 60_000;

	/**
	 * Unified diff between two versions of a source: 'from' (default active)
	 * and 'to' (default inactive), each active, inactive or a version number.
	 */
	private ToolResult diff(AdtClient c, AdtObjectRef ref, String objectUri, JsonObject in, CancelToken cancel)
			throws IOException {
		if (AdtClient.xmlOnly(ref.type())) {
			return ToolResult.error(ref.name() + " has no source text to compare; read its versions with action "
					+ "'versions'.");
		}
		String include = Json.str(in, "include");
		String from = side(Json.str(in, "from"), "active");
		String to = side(Json.str(in, "to"), "inactive");
		List<AdtRevisions.Revision> revisions = null;
		String[] texts = new String[2];
		String[] sides = { from, to };
		for (int i = 0; i < 2; i++) {
			String v = sides[i];
			if (v.equals("active") || v.equals("inactive")) {
				texts[i] = c.readSource(objectUri, include, v, cancel);
				continue;
			}
			if (revisions == null) {
				revisions = c.revisions(versionsUri(ref, objectUri, include), cancel);
			}
			AdtRevisions.Revision found = null;
			for (AdtRevisions.Revision r : revisions) {
				if (v.equals(r.number()) || v.equals(r.id())) {
					found = r;
				}
			}
			if (found == null) {
				return ToolResult.error("Unknown version '" + v + "'. Use active, inactive or a number from "
						+ "action 'versions'.");
			}
			texts[i] = c.revisionText(found.uri(), cancel);
		}
		LineDiff.Result d = LineDiff.unified(texts[0], texts[1], label(from), label(to), 3);
		String what = ref.name() + (include == null || include.isBlank() || include.equalsIgnoreCase("main") ? ""
				: " (" + include + ")") + ", " + label(from) + " → " + label(to);
		if (d.unchanged()) {
			return ToolResult.ok(what + ": no difference."
					+ (from.equals("active") && to.equals("inactive") ? " There are no saved changes that are not "
							+ "activated yet." : ""));
		}
		String text = d.text();
		if (text.length() > MAX_DIFF_CHARS) {
			text = text.substring(0, MAX_DIFF_CHARS) + "\n… (diff cut; compare single includes or read the versions)";
		}
		return ToolResult.ok(what + ": +" + d.added() + " −" + d.removed() + " lines\n```diff\n" + text + "```");
	}

	private static String side(String value, String def) {
		return value == null || value.isBlank() ? def : value.trim().toLowerCase(Locale.ROOT);
	}

	private static String label(String side) {
		return side.equals("active") || side.equals("inactive") ? side : "version " + side;
	}

	private static String versionsUri(AdtObjectRef ref, String objectUri, String include) {
		String type = ref.type() == null ? "" : ref.type().toUpperCase(Locale.ROOT);
		if (type.startsWith("DDLS") || type.startsWith("DCLS")) {
			return objectUri + "/versions";
		}
		if (include != null && !include.isBlank() && !include.equalsIgnoreCase("main")) {
			return AdtObjectRef.sourceUri(objectUri, include) + "/versions";
		}
		return objectUri + "/source/main/versions";
	}

	private static final Pattern CLASS_NAME = Pattern.compile("(?:/[A-Z0-9_]+/)?[A-Z0-9_]+");

	private ToolResult navigate(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem sys = system(in);
		AdtClient c = client(sys);
		String action = Json.str(in, "action");
		String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
		if (a.equals("hierarchy")) {
			String name = Json.str(in, "name").trim().toUpperCase(Locale.ROOT);
			if (!CLASS_NAME.matcher(name).matches()) {
				return ToolResult.error("Invalid class name " + name + ".");
			}
			AdtClient.TableData own = c.tableContents(
					"SELECT clsname, refclsname, reltype FROM seometarel WHERE clsname = '" + name + "'", 100, cancel);
			AdtClient.TableData sub = c.tableContents(
					"SELECT clsname FROM seometarel WHERE refclsname = '" + name + "' AND reltype = '2'", 100, cancel);
			String superclass = "";
			List<String> interfaces = new ArrayList<>();
			int refCol = own.columns().indexOf("REFCLSNAME");
			int typeCol = own.columns().indexOf("RELTYPE");
			for (List<String> row : own.rows()) {
				String rel = row.get(typeCol).trim();
				if (rel.equals("2")) {
					superclass = row.get(refCol).trim();
				} else if (rel.equals("1")) {
					interfaces.add(row.get(refCol).trim());
				}
			}
			List<String> subclasses = sub.rows().stream().map(r -> r.get(0).trim()).toList();
			// customer classes of other packages are left out, as everywhere in the chat
			Predicate<AdtObjectRef> allowed = scopeFilter(sys, c, cancel);
			List<String> hidden = new ArrayList<>();
			Predicate<String> keepClass = n -> keep(allowed, n, "CLAS/OC", hidden);
			if (!superclass.isEmpty() && !keepClass.test(superclass)) {
				superclass = "";
			}
			interfaces = interfaces.stream().filter(n -> keep(allowed, n, "INTF/OI", hidden)).toList();
			subclasses = subclasses.stream().filter(keepClass).toList();
			return ToolResult.ok(name + ": superclass " + (superclass.isEmpty() ? "none" : superclass) + "; interfaces "
					+ (interfaces.isEmpty() ? "none" : String.join(", ", interfaces)) + "; subclasses "
					+ (subclasses.isEmpty() ? "none" : String.join(", ", subclasses)) + "."
					+ (hidden.isEmpty() ? "" : "\n" + OUTSIDE_PACKAGE + String.join(", ", hidden) + "\n" + readOnRequest(sys, null)));
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		String objectUri = AdtObjectRef.objectUri(ref.uri());
		String sourceUri = AdtObjectRef.sourceUri(objectUri, Json.str(in, "include"));
		int line = Json.integer(in, "line", 0);
		int column = Math.max(0, Json.integer(in, "column", 0));
		if (a.equals("impact")) {
			if (!ref.type().toUpperCase(Locale.ROOT).startsWith("DDLS")) {
				return ToolResult.error("'impact' is for CDS views (DDLS); " + ref.name() + " is " + ref.type()
						+ ". Use 'references' for other objects.");
			}
			return ToolResult.ok(AdtRelations.impact(c, ref, flag(in, "include_indirect", false),
					scopeFilter(sys, c, cancel), cancel));
		}
		if (a.equals("extensions")) {
			String t = ref.type().toUpperCase(Locale.ROOT);
			if (t.startsWith("TABL")) {
				return ToolResult.ok(AdtExtensions.ddic(c, ref, cancel));
			}
			if (t.startsWith("BDEF")) {
				return ToolResult.ok(AdtExtensions.bdef(c, ref, scopeFilter(sys, c, cancel), cancel));
			}
			return ToolResult.error("'extensions' is for tables and structures (TABL) and behavior definitions (BDEF); "
					+ ref.name() + " is " + ref.type() + ".");
		}
		if (a.equals("structure")) {
			if (!ref.type().toUpperCase(Locale.ROOT).startsWith("TABL")) {
				return ToolResult.error("'structure' is for tables and structures (TABL); " + ref.name() + " is "
						+ ref.type() + ".");
			}
			return ToolResult.ok(AdtRelations.structure(c, ref, flag(in, "appends", true), cancel));
		}
		if (a.equals("references")) {
			String uri = line > 0 ? sourceUri + "#start=" + line + "," + column : objectUri;
			List<AdtObjectRef> refs = c.whereUsed(uri, cancel);
			Predicate<AdtObjectRef> allowed = scopeFilter(sys, c, cancel);
			List<String> hidden = new ArrayList<>();
			refs = refs.stream().filter(r -> {
				boolean ok = allowed.test(r);
				if (!ok) {
					hidden.add(r.name());
				}
				return ok;
			}).toList();
			String hiddenNote = hidden.isEmpty() ? "" : OUTSIDE_PACKAGE + String.join(", ", hidden) + "\n" + readOnRequest(sys, null);
			if (refs.isEmpty()) {
				return ToolResult.ok(hiddenNote + "No references found"
						+ (hidden.isEmpty() ? "." : " in the development package or SAP's objects."));
			}
			StringBuilder sb = new StringBuilder(hiddenNote + refs.size() + " references:\n");
			refs.stream().limit(100).forEach(r -> sb.append("- ").append(r.name()).append(" (").append(r.type())
					.append(r.packageName().isEmpty() ? "" : ", " + r.packageName()).append(")\n"));
			return ToolResult.ok(sb.toString());
		}
		if (line < 1) {
			return ToolResult.error("Give 'line' (from 1) and 'column' (from 0).");
		}
		String source = Json.str(in, "source");
		if (source == null || source.isBlank()) {
			source = c.readSource(objectUri, Json.str(in, "include"), cancel);
		}
		if (a.equals("definition")) {
			AdtCodeIntel.Target t = AdtCodeIntel.definition(c, sourceUri, source, line, column, cancel);
			if (t == null) {
				return ToolResult.ok("ADT finds no definition at line " + line + ":" + column + ".");
			}
			String where = AdtObjectRef.objectUri(t.uri());
			return ToolResult.ok("Defined in " + (t.name().isEmpty() ? where.substring(where.lastIndexOf('/') + 1)
					.toUpperCase(Locale.ROOT) : t.name()) + (t.type().isEmpty() ? "" : " (" + t.type() + ")")
					+ (t.line() > 0 ? " line " + t.line() : "") + ": " + t.uri());
		}
		if (a.equals("completion")) {
			List<AdtCodeIntel.Proposal> proposals = AdtCodeIntel.completion(c, sourceUri, source, line, column, cancel);
			if (proposals.isEmpty()) {
				return ToolResult.ok("No completion proposals.");
			}
			StringBuilder sb = new StringBuilder();
			proposals.stream().limit(50).forEach(p -> sb.append(p.text())
					.append(p.description().isEmpty() ? "" : " - " + p.description()).append('\n'));
			return ToolResult.ok(sb.toString());
		}
		return ToolResult.error("action is definition, references, completion, hierarchy, impact or structure.");
	}

	static final String OUTSIDE_PACKAGE = "Customer objects outside the development package, ignored: ";

	/**
	 * How the model gets an object of another package when the task needs it;
	 * empty when the developer cannot be asked. Packages the developer
	 * declined in this chat are named instead: they are not asked for again.
	 *
	 * @param packages the packages of the ignored objects, {@code null} when unknown
	 */
	private String readOnRequest(AdtSystem sys, Collection<String> packages) {
		if (scope == null || !scope.asksForReads()) {
			return "";
		}
		Set<String> refused = new TreeSet<>(scope.refusedPackages(sys.destinationId()));
		String declined = refused.isEmpty() ? ""
				: "The developer did not allow reading package" + (refused.size() == 1 ? " " : "s ")
						+ String.join(", ", refused) + " in this chat: do not use objects of "
						+ (refused.size() == 1 ? "it" : "them") + ".\n";
		if (packages != null && !packages.isEmpty() && packages.stream()
				.allMatch(p -> p != null && refused.contains(p.trim().toUpperCase(Locale.ROOT)))) {
			return declined;
		}
		return "If the task needs one of them (e.g. a table to read or an enhancement spot to implement), read it "
				+ "with adt_read_source or adt_table_contents: Bella asks the developer once per package whether "
				+ "it may be read. Never change it.\n" + declined;
	}

	/** Whether a class or interface of a navigation result may be shown; the others are collected. */
	private static boolean keep(Predicate<AdtObjectRef> allowed, String name, String type, List<String> hidden) {
		if (allowed.test(new AdtObjectRef(AdtObjectRef.uriFor(name, type), name, type, "", ""))) {
			return true;
		}
		hidden.add(name);
		return false;
	}

	private ToolResult editCode(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		AdtObjectRef ref = resolve(c, in, cancel);
		String uri = AdtObjectRef.objectUri(ref.uri());
		String before = c.readSource(uri, null, cancel);
		String after;
		try {
			after = CodeEdits.apply(before, ref.name(), in);
		} catch (ClassSurgery.SurgeryException e) {
			return ToolResult.error(e.getMessage());
		}
		if (after.equals(before)) {
			return ToolResult.ok("Nothing to change in " + ref.name() + ".");
		}
		String action = Json.str(in, "action").trim().toLowerCase(Locale.ROOT);
		// a signature change may break the body until it is rewritten; everything else must stay compilable
		boolean signature = action.equals("edit_method_signature");
		PreCheck pre = preWriteCheck(c, uri, before, after, !signature, cancel);
		if (!signature && pre.added().isPresent()) {
			return ToolResult.error("Not saved: the change would add syntax errors:\n" + pre.added().get());
		}
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeSource(session, uri, null, after, Json.str(in, "transport"), cancel);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		return ToolResult.ok("Saved " + action + " in " + ref.name() + " in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet."
				+ "\n```diff\n" + LineDiff.unified(before, after, "before", "after", 1).text() + "```"
				+ (pre.after() != null ? syntaxReport(pre.after()) : syntaxAfterWrite(c, uri, cancel)));
	}

	/**
	 * Result of SAP's syntax check before a write.
	 *
	 * @param after the messages for the new source, {@code null} when the check could not run
	 * @param added errors the new source has and the old one did not
	 */
	record PreCheck(List<AdtClient.Message> after, Optional<String> added) {
	}

	/**
	 * Checks the new source before it is saved. The old source is only checked when the new one has errors,
	 * so a clean change costs one check, whose result also stands in for the check after saving.
	 *
	 * @param compare whether to find the errors the change adds; without, only {@code after} is filled
	 */
	private static PreCheck preWriteCheck(AdtClient c, String uri, String before, String after, boolean compare,
			CancelToken cancel) {
		List<AdtClient.Message> now;
		try {
			now = c.syntaxCheck(uri, after, cancel);
		} catch (IOException | RuntimeException e) {
			return new PreCheck(null, Optional.empty());
		}
		List<AdtClient.Message> errors = now.stream().filter(m -> m.severity().equals("Error")).toList();
		if (!compare || errors.isEmpty()) {
			return new PreCheck(now, Optional.empty());
		}
		try {
			// compared by text and count: line numbers move with the change, and the same text more often than
			// before (e.g. one more use of an unknown type) is a new error
			Map<String, Integer> old = new HashMap<>();
			c.syntaxCheck(uri, before, cancel).stream().filter(m -> m.severity().equals("Error"))
					.forEach(m -> old.merge(m.text(), 1, Integer::sum));
			List<AdtClient.Message> added = errors.stream()
					.filter(m -> old.merge(m.text(), -1, Integer::sum) < 0).toList();
			return new PreCheck(now, added.isEmpty() ? Optional.empty() : Optional.of(format(added)));
		} catch (IOException | RuntimeException e) {
			return new PreCheck(now, Optional.empty());
		}
	}

	private static String syntaxReport(List<AdtClient.Message> msgs) {
		return msgs.isEmpty() ? "\n\nSyntax check: no errors." : "\n\nSyntax check of the saved version:\n" + format(msgs);
	}

	private ToolResult deleteObject(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		AdtObjectRef ref = resolve(c, in, cancel);
		String uri = AdtObjectRef.objectUri(ref.uri());
		String catalog = AdtApiCatalog.typeOfUri(uri);
		if (catalog != null) {
			// SAP's deletion framework checks what depends on it
			String tr;
			try {
				tr = AdtApiCatalog.delete(c, catalog, ref.name(), Json.str(in, "transport"), cancel);
			} finally {
				c.invalidate(uri);
			}
			return ToolResult.ok("Deleted " + ref.name() + " (" + catalog + ") in " + s.label()
					+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + ".");
		}
		boolean force = in.has("force") && in.get("force").isJsonPrimitive() && in.get("force").getAsBoolean()
				|| uri.startsWith(AdtTableIndex.COLLECTION + "/"); // nothing uses an index by name
		if (!force) {
			// the class relations are written on activation, the where-used index only later (on S/4HANA
			// 2025 at times after minutes): a class implementing or inheriting from it blocks at once
			List<String> dependent = dependentTypes(c, ref, cancel);
			if (!dependent.isEmpty()) {
				return ToolResult.error(ref.name() + " is implemented or inherited by " + dependent.size()
						+ " classes or interfaces, e.g. " + String.join(", ", dependent.stream().limit(10).toList())
						+ ". Not deleted; delete it anyway only if the developer wants that ('force': true).");
			}
			// SAP fills the where-used index of a fresh activation late, sometimes only in part: ask again
			// before an empty list lets the delete go ahead
			List<AdtObjectRef> users = users(c, uri, ref.name(), cancel);
			for (int i = 0; users.isEmpty() && i < whereUsedRetryMillis.length; i++) {
				pause(whereUsedRetryMillis[i], cancel);
				users = users(c, uri, ref.name(), cancel);
			}
			if (!users.isEmpty()) {
				return ToolResult.error(ref.name() + " is used by " + users.size() + " objects, e.g. " + String.join(", ",
						users.stream().limit(10).map(AdtObjectRef::name).toList())
						+ ". Not deleted; delete it anyway only if the developer wants that ('force': true).");
			}
		}
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.delete(session, uri, Json.str(in, "transport"), cancel);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		return ToolResult.ok("Deleted " + ref.name() + " in " + s.label() + (tr.isEmpty() ? "" : " (transport " + tr + ")")
				+ "." + (force ? "" : " The where-used list showed no users."));
	}

	/**
	 * Classes and interfaces that implement, include or inherit from the class
	 * or interface {@code ref} (SEOMETAREL, active or inactive), without itself.
	 * Empty for other types and when the table cannot be read; the where-used
	 * list then decides alone.
	 */
	private static List<String> dependentTypes(AdtClient c, AdtObjectRef ref, CancelToken cancel) throws IOException {
		String type = ref.type() == null ? "" : ref.type().toUpperCase(Locale.ROOT);
		String name = ref.name().trim().toUpperCase(Locale.ROOT);
		if (!(type.startsWith("INTF") || type.startsWith("CLAS")) || !CLASS_NAME.matcher(name).matches()) {
			return List.of();
		}
		AdtClient.TableData rows;
		try {
			rows = c.tableContents("SELECT clsname FROM seometarel WHERE refclsname = '" + name + "'", 100, cancel);
		} catch (IOException e) {
			if (cancel.isCancelled()) {
				throw e;
			}
			return List.of(); // no data preview (authorization, release): where-used only, as before
		}
		return rows.rows().stream().map(r -> r.get(0).trim()).filter(n -> !n.isEmpty() && !n.equalsIgnoreCase(name))
				.distinct().toList();
	}

	/** Objects using {@code uri}, without the object itself. */
	private static List<AdtObjectRef> users(AdtClient c, String uri, String name, CancelToken cancel)
			throws IOException {
		return c.whereUsed(uri, cancel).stream().filter(u -> !u.name().equalsIgnoreCase(name)).toList();
	}

	private static void pause(long millis, CancelToken cancel) throws IOException {
		if (cancel.isCancelled()) {
			throw new IOException("Cancelled; nothing was deleted.");
		}
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new java.io.InterruptedIOException("Interrupted; nothing was deleted.");
		}
	}

	private static String action(JsonObject in) {
		String a = Json.str(in, "action");
		return a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
	}

	private static boolean flag(JsonObject in, String key, boolean def) {
		return in.has(key) && in.get(key).isJsonPrimitive() ? in.get(key).getAsBoolean() : def;
	}

	private ToolResult diagnose(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		int max = Math.max(1, Math.min(200, Json.integer(in, "max_results", 50)));
		String id = Json.str(in, "id");
		String user = Json.str(in, "user");
		switch (action(in)) {
		case "short_dumps" -> {
			return shortDumps(in, cancel);
		}
		case "system_messages" -> {
			return ToolResult.ok(AdtDiagnostics.atom(AdtDiagnostics.get(c, "/sap/bc/adt/runtime/systemmessages?maxResults="
					+ max, AdtDiagnostics.FEED, cancel), max));
		}
		case "gateway_errors" -> {
			if (id != null && !id.isBlank()) {
				String path = "/sap/bc/adt/gw/errorlog/" + AdtDiagnostics.pathSegments(
						id.trim().replaceFirst("^/sap/bc/adt/gw/errorlog/", ""), true, "gateway error id");
				String html = AdtDiagnostics.get(c, path, "text/html, application/xhtml+xml, application/xml;q=0.5", cancel);
				return ToolResult.ok(AdtDiagnostics.cut(html.replaceAll("(?s)<script.*?</script>", "")
						.replaceAll("<[^>]+>", " ").replaceAll("&nbsp;", " ").replaceAll("[ \\t]+", " ")
						.replaceAll("\\s*\\n\\s*", "\n").trim()));
			}
			String query = "?maxResults=" + max + (user == null || user.isBlank() ? "" : "&username=" + AdtClient.enc(user));
			return ToolResult.ok(AdtDiagnostics.atom(AdtDiagnostics.get(c, "/sap/bc/adt/gw/errorlog" + query,
					AdtDiagnostics.FEED, cancel), max));
		}
		case "traces" -> {
			if (id == null || id.isBlank()) {
				return ToolResult.ok(AdtDiagnostics.atom(AdtDiagnostics.get(c, AdtDiagnostics.TRACES,
						AdtDiagnostics.FEED, cancel), max));
			}
			String traceId = AdtDiagnostics.pathSegments(id.trim().replaceFirst("^.*/abaptraces/", ""), false, "trace id");
			String part = Json.str(in, "part");
			String sub = part == null || part.isBlank() ? "hitlist" : part.trim().toLowerCase(Locale.ROOT);
			sub = switch (sub) {
			case "hitlist" -> "hitlist";
			case "statements" -> "statements";
			case "db_accesses", "dbaccesses" -> "dbAccesses";
			default -> null;
			};
			if (sub == null) {
				return ToolResult.error("part is hitlist, statements or db_accesses.");
			}
			return ToolResult.ok(AdtDiagnostics.traceAnalysis(c, traceId, sub, max, cancel));
		}
		case "trace_requests" -> {
			String u = user == null || user.isBlank() ? s.user() : user;
			return ToolResult.ok(AdtDiagnostics.atom(AdtDiagnostics.get(c, AdtDiagnostics.TRACES + "/requests?user="
					+ AdtClient.enc(u == null ? "" : u.toUpperCase(Locale.ROOT)), AdtDiagnostics.FEED, cancel), max));
		}
		case "sql_trace_state" -> {
			return ToolResult.ok(AdtDiagnostics.compact(AdtDiagnostics.get(c, AdtDiagnostics.ST05_STATE,
					AdtDiagnostics.ST05_STATE_TYPE, cancel), 100));
		}
		case "sql_trace_directory" -> {
			return ToolResult.ok(AdtDiagnostics.compact(AdtDiagnostics.get(c, "/sap/bc/adt/st05/trace/directory",
					"application/*", cancel), 50) + "SAP shows recorded SQL statements in the SQL trace analysis "
					+ "(the URL above, or ST05 in SAP GUI); ADT has no API for them.");
		}
		case "authorization_trace" -> {
			AdtClient.TableData rows = c.tableContents(AdtDiagnostics.authorizationTraceSql(user,
					Json.str(in, "auth_object"), flag(in, "only_failures", false)), max, cancel);
			if (rows.rows().isEmpty()) {
				return ToolResult.ok("No authorization trace entries match. The trace must be on (profile parameter "
						+ "auth/auth_user_trace, STUSERTRACE).");
			}
			StringBuilder sb = new StringBuilder(String.join(" | ", rows.columns()) + "\n");
			rows.rows().forEach(r -> sb.append(String.join(" | ", r)).append('\n'));
			return ToolResult.ok(sb + "RC 0 passed, 4 no authorization, 12 no authorization for the object.");
		}
		case "atc_variants" -> {
			String filter = Json.str(in, "filter");
			String xml = AdtDiagnostics.get(c, "/sap/bc/adt/atc/variants?name="
					+ AdtClient.enc(filter == null || filter.isBlank() ? "*" : filter.trim()),
					"application/vnd.sap.adt.nameditems.v1+xml", cancel);
			StringBuilder sb = new StringBuilder("ATC check variants:\n");
			for (String[] v : AdtDiagnostics.namedItems(xml)) {
				if (!v[0].isEmpty()) {
					sb.append("- ").append(v[0]).append(v[1].isEmpty() ? "" : "  " + v[1]).append('\n');
				}
			}
			return ToolResult.ok(sb.toString());
		}
		case "odata_request" -> {
			return ToolResult.ok(AdtHttp.odataRequest(c, Json.str(in, "url"), AdtHttp.headers(in), cancel));
		}
		case "cds_testcases", "cds_sql" -> {
			String cds = Json.str(in, "name");
			if (cds == null || cds.isBlank()) {
				return ToolResult.error("Give 'name', the CDS view.");
			}
			return ToolResult.ok(action(in).equals("cds_sql") ? AdtDiagnostics.cdsSql(c, cds, cancel)
					: AdtDiagnostics.cdsTestCases(c, cds, cancel));
		}
		case "inactive_objects" -> {
			return ToolResult.ok(AdtDiagnostics.inactiveObjects(c, cancel));
		}
		case "components" -> {
			return ToolResult.ok(AdtDiagnostics.components(c, cancel));
		}
		default -> {
			return ToolResult.error("Unknown action; see the tool description.");
		}
		}
	}

	private ToolResult httpSend(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		// checked before a session is opened
		String method = AdtHttp.checkMethod(Json.str(in, "method"));
		String url = AdtHttp.checkUrl(Json.str(in, "url"), false);
		Map<String, String> headers = AdtHttp.headers(in);
		String tokenUrl = Json.str(in, "token_url");
		if (tokenUrl != null && !tokenUrl.isBlank()) {
			tokenUrl = AdtHttp.checkUrl(tokenUrl, false);
		}
		String contentType = Json.str(in, "content_type");
		String bodyType = contentType != null && !contentType.isBlank() ? contentType
				: headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Content-Type"))
						.map(Map.Entry::getValue).findFirst().orElse(null);
		AdtHttp.checkBody(Json.str(in, "body"), bodyType);
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			return ToolResult.ok(AdtHttp.send(session, method, url, headers, Json.str(in, "body"), contentType,
					tokenUrl, cancel));
		}
	}

	private ToolResult traceControl(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String user = Json.str(in, "user");
		switch (action(in)) {
		case "trace_start" -> {
			String u = user == null || user.isBlank() ? s.user() : user;
			if (u == null || u.isBlank()) {
				return ToolResult.error("Give 'user', the user whose next execution is traced.");
			}
			String armed = AdtDiagnostics.startTrace(c, u, s.client(), Json.str(in, "process_type"),
					Json.str(in, "object_type"), flag(in, "sql_trace", true), Json.integer(in, "max_executions", 1),
					Json.integer(in, "expires_hours", 24), "Bella trace", cancel);
			return ToolResult.ok("Trace armed for " + u.toUpperCase(Locale.ROOT) + ":\n" + armed
					+ "Run the program or request now, then read it with adt_diagnose 'traces'.");
		}
		case "trace_cancel" -> {
			String path = AdtDiagnostics.traceRequestPath(Json.str(in, "id"));
			AdtResponse r = c.exchange(AdtRequest.delete(path), cancel);
			if (!r.ok()) {
				return ToolResult.error("Could not cancel the trace: " + AdtErrors.message(r));
			}
			return ToolResult.ok("Trace request cancelled.");
		}
		case "set_sql_trace" -> {
			if (!in.has("on") || !in.get("on").isJsonPrimitive()) {
				return ToolResult.error("Give 'on': true or false.");
			}
			boolean on = in.get("on").getAsBoolean();
			String state = AdtDiagnostics.get(c, AdtDiagnostics.ST05_STATE, AdtDiagnostics.ST05_STATE_TYPE, cancel);
			AdtResponse r = c.exchange(AdtRequest.put(AdtDiagnostics.ST05_STATE,
					AdtDiagnostics.withSqlTrace(state, on, user), AdtDiagnostics.ST05_STATE_TYPE)
					.withHeader("Accept", AdtDiagnostics.ST05_STATE_TYPE), cancel);
			if (!r.ok()) {
				return ToolResult.error("Could not change the SQL trace: " + AdtErrors.message(r));
			}
			return ToolResult.ok("SQL trace (ST05) " + (on ? "on" : "off")
					+ (user == null || user.isBlank() ? "" : " for " + user.toUpperCase(Locale.ROOT)) + ".");
		}
		default -> {
			return ToolResult.error("action is trace_start, trace_cancel or set_sql_trace.");
		}
		}
	}

	private ToolResult transportManage(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String request = Json.str(in, "request");
		boolean withTasks = flag(in, "with_tasks", false);
		switch (action(in)) {
		case "create" -> {
			String type = Json.str(in, "request_type");
			type = type == null || type.isBlank() ? "K" : type.trim().toUpperCase(Locale.ROOT);
			if (type.equals("W")) {
				return ToolResult.ok(AdtManage.createCustomizingRequest(c, Json.str(in, "description"),
						Json.str(in, "package"), Json.str(in, "transport_layer"), Json.str(in, "target"), cancel)
						+ " in " + s.label() + ".");
			}
			if (!type.equals("K")) {
				return ToolResult.error("request_type is K (workbench, default) or W (customizing).");
			}
			String id = AdtManage.createTransport(c, Json.str(in, "description"), Json.str(in, "package"),
					Json.str(in, "transport_layer"), Json.str(in, "target"), cancel);
			return ToolResult.ok("Created transport request " + id + " in " + s.label() + ".");
		}
		case "reassign" -> {
			AdtManage.reassign(c, request, Json.str(in, "owner"), withTasks, cancel);
			return ToolResult.ok(request.trim().toUpperCase(Locale.ROOT) + " now belongs to "
					+ Json.str(in, "owner").trim().toUpperCase(Locale.ROOT) + (withTasks ? ", with its open tasks." : "."));
		}
		case "delete" -> {
			AdtManage.deleteTransport(c, request, withTasks, cancel);
			return ToolResult.ok("Deleted " + request.trim().toUpperCase(Locale.ROOT) + (withTasks ? " and its tasks." : "."));
		}
		case "remove_object" -> {
			String pgmid = Json.str(in, "pgmid");
			String type = Json.str(in, "object_type");
			String name = Json.str(in, "object_name");
			if (pgmid == null || type == null || name == null) {
				return ToolResult.error("Give 'pgmid', 'object_type' and 'object_name', e.g. R3TR CLAS ZCL_X.");
			}
			String task = AdtManage.removeObject(c, request, pgmid, type, name, cancel);
			return ToolResult.ok("Removed " + pgmid.toUpperCase(Locale.ROOT) + " " + type.toUpperCase(Locale.ROOT) + " "
					+ name.toUpperCase(Locale.ROOT) + " from task " + task + ".");
		}
		default -> {
			return ToolResult.error("action is create, reassign, delete or remove_object; releasing is not possible.");
		}
		}
	}

	private ToolResult packageManage(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String rawName = Json.str(in, "name");
		if (rawName == null || rawName.isBlank()) {
			return ToolResult.error("Give 'name', the package.");
		}
		String name = rawName.trim().toUpperCase(Locale.ROOT);
		switch (action(in)) {
		case "create" -> {
			String description = Json.str(in, "description");
			if (description == null || description.isBlank()) {
				return ToolResult.error("Give 'description'.");
			}
			boolean first = scope != null && creatingFirstPackage("adt_package_manage", in, s);
			String tr = Json.str(in, "transport");
			AdtManage.createPackage(c, AdtManage.packageXml(name, description, Json.str(in, "super_package"),
					Json.str(in, "software_component"), Json.str(in, "transport_layer"), Json.str(in, "package_type"),
					s.user()), tr, cancel);
			if (first) {
				// the developer asked for it: the chat develops in the new package, with its request
				scope.developerPackage(s.destinationId(), name);
				if (tr != null && !tr.isBlank() && !DevScope.local(name)) {
					scope.transport(s.destinationId(), tr);
				}
				return ToolResult.ok("Created package " + name + " in " + s.label() + "; it is now the development "
						+ "package" + (tr == null || tr.isBlank() ? "" : ", with transport request "
								+ tr.trim().toUpperCase(Locale.ROOT)) + ".");
			}
			return ToolResult.ok("Created package " + name + " in " + s.label() + ".");
		}
		case "delete" -> {
			try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
				AdtClient.delete(session, AdtManage.packageUri(name), Json.str(in, "transport"), cancel);
			}
			return ToolResult.ok("Deleted package " + name + ".");
		}
		default -> {
			return ToolResult.error("action is create or delete.");
		}
		}
	}

	private ToolResult git(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		String provider = Json.str(in, "provider");
		if ("gcts".equalsIgnoreCase(provider)) {
			return ToolResult.ok(AdtGit.gcts(c, action(in), Json.str(in, "repo"), Json.integer(in, "limit", 20), cancel));
		}
		switch (action(in)) {
		case "repos" -> {
			List<AdtGit.Repo> repos = AdtGit.repos(c, cancel);
			if (repos.isEmpty()) {
				return ToolResult.ok("No abapGit repositories.");
			}
			StringBuilder sb = new StringBuilder();
			repos.forEach(r -> sb.append("- ").append(r.pkg()).append("  ").append(r.url())
					.append(r.branch().isEmpty() ? "" : "  " + r.branch()).append("  key ").append(r.key()).append('\n'));
			return ToolResult.ok(sb.toString());
		}
		case "check" -> {
			AdtGit.Repo repo = AdtGit.repo(c, Json.str(in, "repo"), cancel);
			AdtResponse r = c.exchange(AdtRequest.post(repo.link("check"), AdtGit.REPO_V3, "", null), cancel);
			return r.ok() && (r.body() == null || r.body().isBlank()) ? ToolResult.ok("The repository is consistent.")
					: ToolResult.ok("abapGit reports: " + AdtDiagnostics.cut(AdtErrors.message(r)));
		}
		default -> {
			return ToolResult.error("abapgit actions: repos, check; gcts actions: repos, system, branches, history, objects.");
		}
		}
	}

	private ToolResult gitWrite(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		List<String> patterns = packagePatterns(writePackages.get());
		switch (action(in)) {
		case "clone" -> {
			String url = Json.str(in, "url");
			String pkg = Json.str(in, "package");
			if (url == null || !url.trim().matches("https://[^\\s@]+") || pkg == null || pkg.isBlank()) {
				return ToolResult.error("Give 'url' (an https URL without credentials) and 'package'.");
			}
			Optional<String> refused = patterns.isEmpty() ? Optional.empty()
					: checkPackage(pkg.trim().toUpperCase(Locale.ROOT), pkg.trim().toUpperCase(Locale.ROOT), patterns);
			if (refused.isPresent()) {
				return ToolResult.error(refused.get());
			}
			AdtResponse r = c.exchange(AdtRequest.post(AdtGit.ABAPGIT + "/repos", AdtGit.OBJECTS,
					AdtGit.repoXml(pkg.trim(), url.trim(), Json.str(in, "branch"), Json.str(in, "transport")),
					AdtGit.REPO_V3), cancel);
			if (!r.ok()) {
				return ToolResult.error("Clone failed: " + AdtErrors.message(r));
			}
			return ToolResult.ok("Cloned " + url.trim() + " into " + pkg.trim().toUpperCase(Locale.ROOT) + ". "
					+ AdtGit.objectResult(r.body()));
		}
		case "pull", "switch_branch", "push" -> {
			AdtGit.Repo repo = AdtGit.repo(c, Json.str(in, "repo"), cancel);
			Optional<String> refused = patterns.isEmpty() ? Optional.empty() : checkPackage(repo.pkg(), repo.pkg(), patterns);
			if (refused.isPresent()) {
				return ToolResult.error(refused.get());
			}
			if (action(in).equals("pull")) {
				AdtResponse r = c.exchange(AdtRequest.post(AdtGit.ABAPGIT + "/repos/" + AdtClient.enc(repo.key()) + "/pull",
						AdtGit.OBJECTS, AdtGit.repoXml(repo.pkg(), repo.url(), repo.branch(), Json.str(in, "transport")),
						AdtGit.REPO_V3), cancel);
				if (!r.ok()) {
					return ToolResult.error("Pull failed: " + AdtErrors.message(r));
				}
				return ToolResult.ok("Pulled " + repo.url() + " into " + repo.pkg() + ". " + AdtGit.objectResult(r.body()));
			}
			if (action(in).equals("switch_branch")) {
				String branch = Json.str(in, "branch");
				if (branch == null || branch.isBlank()) {
					return ToolResult.error("Give 'branch'.");
				}
				AdtResponse r = c.exchange(AdtRequest.post(AdtGit.ABAPGIT + "/repos/" + AdtClient.enc(repo.key())
						+ "/branches/" + AdtClient.enc(branch.trim()) + "?create=" + flag(in, "create", false),
						AdtGit.REPO_V3, "", null), cancel);
				if (!r.ok()) {
					return ToolResult.error("Switching the branch failed: " + AdtErrors.message(r));
				}
				return ToolResult.ok(repo.pkg() + " is on branch " + branch.trim() + " now.");
			}
			String comment = Json.str(in, "comment");
			if (comment == null || comment.isBlank()) {
				return ToolResult.error("Give 'comment', the commit message.");
			}
			String stagePath = repo.link("stage");
			AdtResponse stage = c.exchange(AdtRequest.get(stagePath, AdtGit.STAGE_V1), cancel);
			if (!stage.ok()) {
				return ToolResult.error("Staging failed: " + AdtErrors.message(stage));
			}
			String objects = Json.str(in, "objects");
			List<String> only = objects == null || objects.isBlank() ? List.of()
					: List.of(objects.split("\\s*,\\s*")).stream().map(String::trim).toList();
			String payload = AdtGit.stagingPayload(stage.body(), only, comment, Json.str(in, "author_name"),
					Json.str(in, "author_email"));
			AdtResponse push = c.exchange(AdtRequest.post(repo.link("push"), AdtGit.STAGE_V1, payload, AdtGit.STAGE_V1),
					cancel);
			if (!push.ok()) {
				return ToolResult.error("Push failed: " + AdtErrors.message(push));
			}
			return ToolResult.ok("Pushed the changes of " + repo.pkg() + " to " + repo.url() + ".");
		}
		default -> {
			return ToolResult.error("action is clone, pull, switch_branch or push.");
		}
		}
	}

	private ToolResult rap(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String rawName = Json.str(in, "name");
		if (rawName == null || rawName.isBlank()) {
			return ToolResult.error("Give 'name': the behavior pool or the service binding.");
		}
		String name = rawName.trim().toUpperCase(Locale.ROOT);
		switch (action(in)) {
		case "generate_service" -> {
			AdtServiceGenerator.Result r;
			try {
				r = AdtServiceGenerator.generate(c, Json.str(in, "generator"), name, Json.str(in, "package"),
						Json.str(in, "transport"), Json.str(in, "changes"), s.language(), flag(in, "dry_run", false),
						cancel);
			} finally {
				if (!flag(in, "dry_run", false)) {
					inactive.remove(s.destinationId());
				}
			}
			return r.error() ? ToolResult.error(r.text()) : ToolResult.ok(r.text());
		}
		case "generate_handlers" -> {
			String classUri = AdtObjectRef.uriFor(name, "CLAS");
			String main = c.readSource(classUri, null, cancel);
			String bdef = Json.str(in, "bdef");
			bdef = bdef == null || bdef.isBlank() ? AdtRap.behaviorOf(main) : bdef.trim().toUpperCase(Locale.ROOT);
			if (bdef == null) {
				return ToolResult.error(name + " is no behavior pool (no FOR BEHAVIOR OF); give 'bdef'.");
			}
			String bdefSource = c.readSource(AdtObjectRef.uriFor(bdef, "BDEF"), null, cancel);
			Map<String, List<AdtRap.Handler>> handlers = AdtRap.handlers(bdefSource);
			String include;
			try {
				include = c.readSource(classUri, "implementations", cancel);
			} catch (AdtException e) {
				include = "";
			}
			List<String> added = new ArrayList<>();
			String scaffolded;
			try {
				scaffolded = AdtRap.scaffold(include, handlers, added);
			} catch (ClassSurgery.SurgeryException e) {
				return ToolResult.error("Cannot add the handlers: " + e.getMessage());
			}
			if (added.isEmpty()) {
				return ToolResult.ok(name + " already has all handler methods " + bdef + " requires.");
			}
			if (flag(in, "dry_run", false)) {
				return ToolResult.ok("Would add " + String.join(", ", added) + " (not saved):\n```abap\n" + scaffolded
						+ "\n```");
			}
			String tr;
			try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
				tr = AdtClient.writeSource(session, classUri, "implementations", scaffolded, Json.str(in, "transport"),
						cancel);
			} finally {
				c.invalidate(classUri);
				inactive.remove(s.destinationId());
			}
			return ToolResult.ok("Added " + String.join(", ", added) + " to the local types of " + name
					+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet; implement the methods with "
					+ "adt_write_source (include implementations).");
		}
		case "publish_srvb", "unpublish_srvb" -> {
			String uri = AdtDdic.objectUri("SRVB", name, null);
			String[] versions = AdtRap.bindingVersions(c.readMetadata(uri, cancel));
			return ToolResult.ok(AdtRap.publish(c, name, action(in).equals("publish_srvb"), versions[0], versions[1],
					cancel));
		}
		default -> {
			return ToolResult.error("action is generate_handlers, publish_srvb or unpublish_srvb.");
		}
		}
	}

	private static final String BSP = "/sap/bc/adt/filestore/ui5-bsp/objects";

	private static final Pattern CATALOG_KEY = Pattern.compile("Catalogs\\('([^']*)'\\)");

	/**
	 * The catalog id, also from the entity URL in a catalog's
	 * {@code __metadata} (…/Catalogs('%2FUI2%2FCATALOG_ALL')), which models
	 * take for the id.
	 */
	static String catalogId(String catalog) {
		String c = catalog.trim();
		Matcher m = CATALOG_KEY.matcher(c);
		return m.find() ? java.net.URLDecoder.decode(m.group(1), java.nio.charset.StandardCharsets.UTF_8) : c;
	}

	private ToolResult ui5(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		String app = Json.str(in, "app");
		String path = Json.str(in, "path");
		switch (action(in)) {
		case "apps" -> {
			String filter = Json.str(in, "filter");
			return ToolResult.ok(AdtDiagnostics.atom(AdtDiagnostics.get(c, BSP + "?maxResults=200"
					+ (filter == null || filter.isBlank() ? "" : "&name=" + AdtClient.enc(filter.trim())),
					"application/atom+xml", cancel), 200));
		}
		case "files", "file" -> {
			if (app == null || app.isBlank()) {
				return ToolResult.error("Give 'app'.");
			}
			String clean = path == null ? "" : path.trim().replaceFirst("^/+", "");
			if (clean.contains("..")) {
				return ToolResult.error("Invalid path.");
			}
			String object = clean.isEmpty() ? app.trim().toUpperCase(Locale.ROOT)
					: app.trim().toUpperCase(Locale.ROOT) + "/" + clean;
			String body = AdtDiagnostics.get(c, BSP + "/" + AdtClient.enc(object) + "/content",
					action(in).equals("files") ? "application/atom+xml" : "*/*", cancel);
			return ToolResult.ok(action(in).equals("files") ? AdtDiagnostics.atom(body, 300) : AdtDiagnostics.cut(body));
		}
		case "deploy_info" -> {
			if (app == null || app.isBlank()) {
				return ToolResult.error("Give 'app'.");
			}
			return ToolResult.ok(AdtDiagnostics.json(AdtDiagnostics.get(c, "/sap/opu/odata/UI5/ABAP_REPOSITORY_SRV/"
					+ "Repositories('" + AdtClient.enc(app.trim().toUpperCase(Locale.ROOT)) + "')?$format=json",
					"application/json", cancel)));
		}
		case "flp_catalogs", "flp_groups", "flp_tiles" -> {
			String base = "/sap/opu/odata/UI2/PAGE_BUILDER_CUST";
			String query = switch (action(in)) {
			case "flp_catalogs" -> "/Catalogs?$format=json&$top=500&$select=id,domainId,title,type,scope,chipCount";
			case "flp_groups" -> "/Pages?$format=json&$top=500&$select=id,title,catalogId,layout&$filter=catalogId%20eq%20'"
					+ "%2FUI2%2FFLPD_CATALOG'";
			default -> {
				String catalog = Json.str(in, "catalog");
				if (catalog == null || catalog.isBlank()) {
					yield null;
				}
				String page = "X-SAP-UI2-CATALOGPAGE:" + catalogId(catalog).replaceFirst("^X-SAP-UI2-CATALOGPAGE:", "");
				yield "/Pages('" + AdtClient.enc(page) + "')/PageChipInstances?$format=json&$top=500"
						+ "&$select=pageId,instanceId,chipId,title,configuration";
			}
			};
			if (query == null) {
				return ToolResult.error("Give 'catalog'.");
			}
			if (action(in).equals("flp_tiles")) {
				String page = AdtDiagnostics.getOrNull(c, base + query, "application/json", cancel);
				if (page == null) {
					// catalogs without a catalog page (e.g. /UI2/CATALOG_ALL): their chips, without tile configuration
					String id = catalogId(Json.str(in, "catalog")).replaceFirst("^X-SAP-UI2-CATALOGPAGE:", "");
					String chips = "/Catalogs('" + AdtClient.enc(id) + "')/Chips?$format=json&$top=500"
							+ "&$select=id,title,description";
					return ToolResult.ok("This catalog has no catalog page; its chips (no tile configuration):\n"
							+ AdtDiagnostics.json(AdtDiagnostics.get(c, base + chips, "application/json", cancel)));
				}
				return ToolResult.ok(AdtDiagnostics.json(page));
			}
			return ToolResult.ok(AdtDiagnostics.json(AdtDiagnostics.get(c, base + query, "application/json", cancel)));
		}
		default -> {
			return ToolResult.error("action is apps, files, file, deploy_info, flp_catalogs, flp_groups or flp_tiles.");
		}
		}
	}

	private ToolResult format(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		String action = Json.str(in, "action");
		if ("get_settings".equalsIgnoreCase(action)) {
			AdtQuickfix.Settings st = AdtQuickfix.settings(c, cancel);
			return ToolResult.ok("Pretty printer: indentation " + (st.indentation() ? "on" : "off") + ", keywords "
					+ st.style() + ".");
		}
		String source = Json.str(in, "source");
		if (source == null || source.isBlank()) {
			String name = Json.str(in, "name");
			if (name == null || name.isBlank()) {
				return ToolResult.error("Give 'source' or 'name'.");
			}
			AdtObjectRef ref = resolve(c, in, cancel);
			source = c.readSource(AdtObjectRef.objectUri(ref.uri()), Json.str(in, "include"), cancel);
		}
		String formatted = AdtQuickfix.prettyPrint(c, source, cancel);
		return ToolResult.ok(formatted.equals(source) ? "Already formatted; nothing changes."
				: "Formatted (not saved):\n```abap\n" + formatted + "\n```");
	}

	private ToolResult writeSettings(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		String style = Json.str(in, "style");
		if (style == null || !AdtQuickfix.STYLES.contains(style.trim())) {
			return ToolResult.error("style is one of " + String.join(", ", AdtQuickfix.STYLES) + ".");
		}
		boolean indentation = !in.has("indentation") || !in.get("indentation").isJsonPrimitive()
				|| in.get("indentation").getAsBoolean();
		AdtQuickfix.writeSettings(client(s), new AdtQuickfix.Settings(indentation, style.trim()), cancel);
		return ToolResult.ok("Pretty printer settings of " + s.label() + ": indentation " + (indentation ? "on" : "off")
				+ ", keywords " + style.trim() + ".");
	}

	private ToolResult textElements(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		AdtObjectRef ref = resolve(c, in, cancel);
		String part = textPart(in);
		String texts = c.textElements(ref.type(), ref.name(), part, cancel);
		return ToolResult.ok(texts.isBlank() ? "No " + part + " maintained for " + ref.name() + "." : texts);
	}

	private ToolResult writeTextElements(JsonObject in, CancelToken cancel) throws IOException {
		String part = textPart(in);
		String texts = Json.str(in, "texts");
		AdtSystem s = system(in);
		AdtClient c = client(s);
		AdtObjectRef ref = resolve(c, in, cancel);
		if (texts == null) {
			return ToolResult.error("Give 'texts', the complete new " + part + ", one entry per line.");
		}
		texts = texts.replace("\r\n", "\n");
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeTextElements(session, ref.type(), ref.name(), part, texts, Json.str(in, "transport"),
					cancel);
		}
		String saved = "Saved the " + part + " of " + ref.name() + " in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")");
		// SAP answers 200 also when it stored the texts differently, so compare what it reads back
		List<String> lost = AdtTextPool.differences(texts, c.textElements(ref.type(), ref.name(), part, cancel));
		if (!lost.isEmpty() && !part.equals("selections")) {
			return ToolResult.error(saved + ", but SAP did not keep the texts as written:\n- "
					+ String.join("\n- ", lost) + "\nRead the part with adt_text_elements and write it again in the "
					+ "format it shows; if that does not help, ask the developer to maintain the texts in SE38.");
		}
		if (!lost.isEmpty() && AdtTextPool.entries(texts).size() <= lost.size()) {
			return selectionTextsByHand(ref.name(), texts, saved, lost); // none kept: nothing to activate
		}
		// selection texts SAP kept are activated even when others were dropped
		String activation = activateTextPool(s, c, ref, cancel);
		if (!lost.isEmpty()) {
			return selectionTextsByHand(ref.name(), texts, saved + activation.replaceFirst("\\.$", ""), lost);
		}
		return ToolResult.ok(saved + activation);
	}

	/** Activates the text pool of an object; the result is the sentence end for the answer. */
	private String activateTextPool(AdtSystem s, AdtClient c, AdtObjectRef ref, CancelToken cancel)
			throws AdtException {
		String poolUri = AdtClient.textElementsUri(ref.type(), ref.name());
		AdtObjectRef pool = new AdtObjectRef(poolUri, ref.name(), AdtClient.TEXT_POOL, "", "");
		List<AdtClient.Message> msgs;
		try {
			msgs = c.activate(List.of(pool), cancel);
		} catch (IOException e) {
			return ". The texts are still inactive: activating the text pool failed (" + e.getMessage()
					+ "); activate " + ref.name() + " with adt_activate, it takes the pool along.";
		} finally {
			inactive.remove(s.destinationId());
		}
		if (msgs.stream().anyMatch(m -> m.severity().equals("Error"))) {
			return ". The texts are still inactive; activating the text pool reported:\n" + format(msgs);
		}
		return " and activated the text pool.";
	}

	/**
	 * SAP keeps a selection text only for a PARAMETERS or SELECT-OPTIONS of the
	 * active program; for the others it answers 200 and reads back "?...".
	 * Those are left to the developer: the answer lists them for SE38.
	 */
	static ToolResult selectionTextsByHand(String program, String texts, String saved, List<String> lost) {
		StringBuilder sb = new StringBuilder(saved).append(", but SAP did not keep these selection texts:\n- ")
				.append(String.join("\n- ", lost))
				.append("\nSAP keeps selection texts only for PARAMETERS and SELECT-OPTIONS of the active program: "
						+ "activate the program first, then write them again. If they still do not stick, ask the "
						+ "developer to maintain them in SE38 for ").append(program.trim().toUpperCase(Locale.ROOT))
				.append(" (Goto > Text Elements > Selection Texts):");
		// only the dropped ones: the others are stored
		java.util.Set<String> dropped = new java.util.HashSet<>();
		lost.forEach(l -> dropped.add(l.substring(0, Math.max(0, l.indexOf(':')))));
		AdtTextPool.entries(texts).forEach((key, text) -> {
			if (dropped.contains(key)) {
				sb.append("\n- ").append(key).append(": ").append(text);
			}
		});
		return ToolResult.error(sb.toString());
	}

	private static String textPart(JsonObject in) {
		String part = Json.str(in, "part");
		part = part == null || part.isBlank() ? "symbols" : part.trim().toLowerCase(Locale.ROOT);
		if (!AdtClient.TEXT_PARTS.contains(part)) {
			throw new IllegalArgumentException("Unknown part '" + part + "'; use symbols, selections or headings.");
		}
		return part;
	}

	/**
	 * Bella's style check of the code just saved and a syntax check of the
	 * saved (inactive) version, appended to a write's result so the model
	 * fixes them before activating, as ARC-1 does on SAPWrite.
	 */
	private String checksAfterWrite(AdtClient c, String objectUri, String written, boolean methodBody,
			AbapLint.Target target, List<AdtClient.Message> syntax, CancelToken cancel) {
		StringBuilder sb = new StringBuilder();
		List<AbapLint.Finding> lint = methodBody ? AbapLint.checkMethodBody(written, naming.get(), target)
				: AbapLint.check(written, naming.get(), target);
		if (!lint.isEmpty()) {
			sb.append("\n\nBella's style check of the code written")
					.append(methodBody ? " (line numbers count within the method body)" : "")
					.append("; fix the findings that apply before activating:\n").append(AbapLint.format(lint))
					.append(AbapLint.fixHint(written, target, lint));
		}
		try {
			// the check before writing ran on exactly the saved source; no need to ask SAP again
			List<AdtClient.Message> msgs = syntax != null ? syntax : c.syntaxCheck(objectUri, null, true, cancel);
			sb.append(msgs.isEmpty() ? "\n\nSyntax check: no errors."
					: "\n\nSyntax check of the saved version:\n" + format(msgs) + QUICKFIX_HINT);
		} catch (IOException | RuntimeException e) {
			sb.append("\n\nSyntax check could not run: ").append(e.getMessage());
		}
		return sb.toString();
	}

	/** Release and cloud flag of a system for the style check; asked once per system, then cached. */
	private static AbapLint.Target lintTarget(AdtSystem s, AdtClient c, CancelToken cancel) {
		return AdtSystemInfo.of(s.destinationId(), c, cancel).map(AdtClient.SystemInfo::lintTarget)
				.orElse(AbapLint.Target.UNKNOWN);
	}

	/** Bella's CDS rules for a data definition just written, or an empty string. */
	private String cdsChecks(String source, AbapLint.Target target) {
		List<AbapLint.Finding> lint = AbapLint.check(source, naming.get(), target);
		return lint.isEmpty() ? "" : "\n\nBella's CDS check of the code written:\n" + AbapLint.format(lint);
	}

	private ToolResult transportInfo(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		boolean create = in.has("create") && in.get("create").isJsonPrimitive() && in.get("create").getAsBoolean();
		String name = requiredName(in);
		String pkg = Json.str(in, "package");
		String uri;
		if (create) {
			String direct = AdtObjectRef.uriFor(name, AdtClient.searchType(Json.str(in, "type")));
			if (direct == null) {
				return ToolResult.error("Give 'type' (CLAS, INTF, PROG, …) for an object that does not exist yet.");
			}
			uri = direct;
		} else {
			AdtObjectRef ref = resolve(c, in, cancel);
			uri = ref.uri();
			if (pkg == null || pkg.isBlank()) {
				pkg = ref.packageName().isEmpty() ? c.packageOf(uri, cancel) : ref.packageName();
			}
		}
		if (pkg == null || pkg.isBlank()) {
			return ToolResult.error("Give 'package': the package of " + name.toUpperCase(Locale.ROOT) + " is unknown.");
		}
		AdtClient.TransportCheck t = c.transportCheck(uri, pkg.trim().toUpperCase(Locale.ROOT), create ? "I" : "", cancel);
		if (!t.errors().isEmpty()) {
			return ToolResult.error("SAP's transport check failed: " + String.join("; ", t.errors()));
		}
		StringBuilder sb = new StringBuilder(name.toUpperCase(Locale.ROOT)).append(" in package ")
				.append(t.packageName().isEmpty() ? pkg.toUpperCase(Locale.ROOT) : t.packageName()).append(": ");
		if (t.local() || !t.recordingRequired()) {
			return ToolResult.ok(sb.append("local, no transport request needed.").toString());
		}
		sb.append("changes are recorded in a transport request.\n");
		String ask = scope == null ? ""
				: "\nWhich request to use is the developer's decision: ask them, then record it with adt_dev_package "
						+ "'set'. Never use another user's request.";
		if (!t.lockedIn().isEmpty()) {
			// SAP records further changes in that request; other open requests do not matter
			return ToolResult.ok(sb.append("Already locked in request ").append(t.lockedIn())
					.append("; changes go there, pass it as 'transport'.").append(ask).toString());
		}
		if (t.candidates().isEmpty()) {
			sb.append("No open request of the developer fits; ask them for one or offer to create one with adt_transport_manage 'create' (Bella never releases requests).");
		} else {
			sb.append("Open requests that fit:\n");
			t.candidates().forEach(r -> sb.append("- ").append(r).append('\n'));
		}
		return ToolResult.ok(sb.append(ask).toString());
	}

	private ToolResult transports(JsonObject in, CancelToken cancel) throws IOException {
		String action = Json.str(in, "action");
		switch (action == null || action.isBlank() ? "list" : action.trim().toLowerCase(Locale.ROOT)) {
		case "list" -> {
			return listTransports(in, cancel);
		}
		case "layers", "targets" -> {
			JsonObject copy = in.deepCopy();
			copy.addProperty("values", action.trim().toLowerCase(Locale.ROOT));
			return listTransports(copy, cancel);
		}
		case "for_object" -> {
			return transportInfo(in, cancel);
		}
		case "history" -> {
			return transportHistory(in, cancel);
		}
		default -> {
			return ToolResult.error("Unknown action " + action + "; use list, for_object, history, layers or targets.");
		}
		}
	}

	/** The requests an object was changed in, newest first, from the transport noted on each version. */
	private ToolResult transportHistory(JsonObject in, CancelToken cancel) throws IOException {
		AdtClient c = client(system(in));
		AdtObjectRef ref = resolve(c, in, cancel);
		String objectUri = AdtObjectRef.objectUri(ref.uri());
		String include = Json.str(in, "include");
		include = include == null || include.isBlank() ? null : include.trim();
		List<AdtRevisions.Revision> revisions = c.revisions(versionsUri(ref, objectUri, include), cancel);
		if (revisions.isEmpty()) {
			return ToolResult.ok(ref.name() + " has no version history (objects without source, or only local).");
		}
		java.util.LinkedHashMap<String, List<AdtRevisions.Revision>> byTransport = new java.util.LinkedHashMap<>();
		int withoutTransport = 0;
		for (AdtRevisions.Revision r : revisions) {
			if (r.transport().isEmpty()) {
				withoutTransport++;
			} else {
				byTransport.computeIfAbsent(r.transport(), k -> new ArrayList<>()).add(r);
			}
		}
		if (byTransport.isEmpty()) {
			return ToolResult.ok(ref.name() + " has " + revisions.size() + " versions, none of them names a transport "
					+ "request (local or never transported).");
		}
		StringBuilder sb = new StringBuilder("Transport requests of " + ref.name() + ", newest first:\n");
		byTransport.forEach((tr, rs) -> {
			// revisions are newest first
			String last = rs.get(0).timestamp();
			String first = rs.get(rs.size() - 1).timestamp();
			sb.append(tr).append("  ").append(first.equals(last) ? last : first + " – " + last).append("  ")
					.append(String.join(", ", rs.stream().map(AdtRevisions.Revision::author).distinct().toList()))
					.append("  (").append(rs.size()).append(rs.size() == 1 ? " version)" : " versions)").append('\n');
		});
		if (withoutTransport > 0) {
			sb.append(withoutTransport).append(withoutTransport == 1 ? " version" : " versions")
					.append(" without a transport request (e.g. the active or a local one).\n");
		}
		if (ref.type().startsWith("CLAS")) {
			sb.append("Only the ").append(include == null ? "main" : include)
					.append(" include; other includes (testclasses, implementations) have their own history.\n");
		}
		return ToolResult.ok(sb.toString());
	}

	private ToolResult listTransports(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		String user = Json.str(in, "user");
		user = user == null || user.isBlank() ? s.user() : user.trim();
		String status = Json.str(in, "status");
		String values = Json.str(in, "values");
		if (values != null && !values.isBlank()) {
			boolean layers = values.trim().equalsIgnoreCase("layers");
			String xml = AdtDiagnostics.get(client(s), layers ? "/sap/bc/adt/packages/valuehelps/transportlayers"
					: "/sap/bc/adt/cts/transportrequests/valuehelp/target?maxItemCount=200",
					"application/vnd.sap.adt.nameditems.v1+xml", cancel);
			StringBuilder sb = new StringBuilder(layers ? "Transport layers:\n" : "Transport targets:\n");
			for (String[] v : AdtDiagnostics.namedItems(xml)) {
				sb.append("- ").append(v[0].isEmpty() ? "(local)" : v[0]).append(v[1].isEmpty() ? "" : "  " + v[1])
						.append(v[2].isEmpty() ? "" : "  → " + v[2]).append('\n');
			}
			return ToolResult.ok(sb.toString());
		}
		List<AdtTransportRequest> list = client(s).transports(user == null ? "*" : user, status, cancel);
		if (list.isEmpty()) {
			return ToolResult.ok("No " + ("R".equalsIgnoreCase(status) ? "released" : "modifiable")
					+ " transport requests" + (user == null ? "" : " of " + user.toUpperCase(Locale.ROOT)) + ".");
		}
		StringBuilder sb = new StringBuilder();
		for (AdtTransportRequest t : list) {
			sb.append(t.id()).append("  ").append(t.description()).append("  (").append(t.owner());
			if (!t.target().isBlank()) {
				sb.append(", target ").append(t.target());
			}
			sb.append(", ").append(t.tasks().size()).append(" tasks, ").append(t.entries().size()).append(" objects)\n");
		}
		return ToolResult.ok(sb.toString());
	}

	private ToolResult transportReview(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String id = Json.str(in, "request");
		if (id == null || id.isBlank()) {
			return ToolResult.error("Give 'request', the transport request number.");
		}
		Optional<AdtTransportRequest> tr = c.transport(id, cancel);
		if (tr.isEmpty()) {
			return ToolResult.error("Transport request " + id.trim().toUpperCase(Locale.ROOT) + " does not exist.");
		}
		String object = Json.str(in, "object");
		boolean single = object != null && !object.isBlank();
		boolean checks = !in.has("checks") || !in.get("checks").isJsonPrimitive() || in.get("checks").getAsBoolean();
		try {
			String review = TransportReview.build(c, tr.get(), object, checks && !single,
					single ? TransportReview.Limits.SINGLE : TransportReview.Limits.DEFAULT, cancel);
			if (scope != null) {
				scope.transportReviewed(s.destinationId());
				review += "\n\nFor this review, customer objects of every package may be read (not changed) in this "
						+ "chat; no development package is needed for that.";
			}
			return ToolResult.ok(review);
		} catch (CancelToken.CancelledException e) {
			return ToolResult.error("Cancelled.");
		}
	}

	/** Characters of a dump text a tool result carries at most. */
	static final int DUMP_TEXT_CHARS = 12_000;

	private ToolResult shortDumps(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String id = Json.str(in, "id");
		if (id != null && !id.isBlank()) {
			String text = c.dumpText(id, cancel);
			return ToolResult.ok(text.length() > DUMP_TEXT_CHARS
					? text.substring(0, DUMP_TEXT_CHARS) + "\n… (cut after " + DUMP_TEXT_CHARS + " characters)"
					: text);
		}
		String user = Json.str(in, "user");
		user = user == null || user.isBlank() ? s.user() : user.trim().equals("*") ? null : user;
		int max = Math.max(1, Math.min(50, Json.integer(in, "max_results", 10)));
		List<AdtClient.Dump> dumps = c.dumps(user, max, cancel);
		if (dumps.isEmpty()) {
			return ToolResult.ok("No short dumps" + (user == null ? "" : " of " + user.toUpperCase(Locale.ROOT)) + ".");
		}
		StringBuilder sb = new StringBuilder();
		for (AdtClient.Dump d : dumps) {
			sb.append(d.time()).append("  ").append(d.error()).append(" in ").append(d.program()).append(" (")
					.append(d.user()).append(")  id: ").append(d.id()).append('\n');
		}
		return ToolResult.ok(sb.toString());
	}

	private ToolResult writeSource(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		if (Json.str(in, "source") == null && !in.has("old_text")) {
			return ToolResult.error("Give 'source', or 'old_text' and 'new_text'.");
		}
		AdtObjectRef ref = resolve(c, in, cancel);
		String uri = AdtObjectRef.objectUri(ref.uri());
		AdtServerDriven.Type sdo = AdtServerDriven.ofUri(uri);
		String catalog = AdtApiCatalog.typeOfUri(uri);
		if (catalog != null) {
			if (in.has("old_text") || Json.str(in, "method") != null) {
				return ToolResult.error(catalog + " takes 'source' as JSON: the read, or only the fields to change.");
			}
			JsonObject def = AdtApiCatalog.definition(catalog, Json.str(in, "source"), false);
			return ToolResult.ok(saveCatalog(s, c, catalog, ref.name(), uri, def, Json.str(in, "transport"), cancel));
		}
		if (in.has("old_text") && (uri.startsWith(AdtKtd.COLLECTION + "/") || sdo != null)) {
			return ToolResult.error("'old_text' works for ABAP, table and CDS sources; give the complete 'source' for "
					+ ref.name() + ".");
		}
		if (uri.startsWith(AdtKtd.COLLECTION + "/")) {
			return writeKtd(s, c, ref, uri, in, cancel);
		}
		if (sdo != null) {
			return writeServerDriven(s, c, sdo, ref.name(), uri, in, cancel);
		}
		String include = Json.str(in, "include");
		String source = Json.str(in, "source");
		String method = Json.str(in, "method");
		String current = null;
		String expected = null;
		if (in.has("old_text")) {
			if (source != null || method != null && !method.isBlank()) {
				return ToolResult.error("Give either 'old_text' with 'new_text', or 'source' (optionally with 'method').");
			}
			// read fresh: the text is checked again under the lock before saving
			c.invalidate(uri);
			current = c.readSource(uri, include, cancel);
			try {
				source = AbapEdit.replaceOnce(current, Json.str(in, "old_text"), Json.str(in, "new_text"));
			} catch (AbapEdit.NoUniqueMatch e) {
				return ToolResult.error("Not saved: " + e.getMessage());
			}
			expected = current;
		} else if (method != null && !method.isBlank()) {
			current = c.readSource(uri, include, cancel);
			Optional<String> updated = AbapEdit.replaceMethod(current, method, source == null ? "" : source);
			if (updated.isEmpty()) {
				return ToolResult.error("Method " + method.toUpperCase(Locale.ROOT) + " is not implemented in "
						+ ref.name() + ". Implemented methods: " + String.join(", ", AbapSlices.methodNames(current)));
			}
			source = updated.get();
		}
		// CDS, access controls, metadata extensions, behavior and service definitions: Bella's style check
		// understands only ABAP
		String kind = ref.type().replaceFirst("/.*", "");
		boolean abap = AdtDdic.ABAP_SOURCE.contains(kind) || kind.isEmpty();
		boolean mainSource = include == null || include.isBlank() || include.equalsIgnoreCase("main");
		PreCheck pre = null;
		if (abap && mainSource && source != null) {
			// SAP's syntax check before saving: the compiler knows the real DDIC, unlike a local parser
			if (current == null) {
				try {
					current = c.readSource(uri, null, cancel);
				} catch (IOException | RuntimeException e) {
					// without the old source the check cannot tell new errors from old ones; the write goes on
					Log.info("adt", "no check before writing " + ref.name() + ": " + e.getMessage());
				}
			}
			pre = current == null ? null : preWriteCheck(c, uri, current, source, true, cancel);
			if (pre != null && pre.added().isPresent() && !flag(in, "allow_errors", false)) {
				return ToolResult.error("Not saved: the new source adds syntax errors:\n" + pre.added().get()
						+ QUICKFIX_HINT + "\nFix them and write again. Only if the errors are an intended step "
						+ "(e.g. a method another write adds next), write with 'allow_errors': true.");
			}
		}
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeSource(session, uri, include, source, Json.str(in, "transport"), expected, cancel);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		boolean oneMethod = method != null && !method.isBlank();
		String checks = abap
				? checksAfterWrite(c, uri, oneMethod ? Json.str(in, "source") : source, oneMethod,
						lintTarget(s, c, cancel), pre == null ? null : pre.after(), cancel)
				: syntaxAfterWrite(c, uri, cancel)
						+ (kind.equals("DDLS") ? cdsChecks(source, lintTarget(s, c, cancel)) : "");
		return ToolResult.ok("Saved " + (expected != null ? "the replaced text in " : "")
				+ (oneMethod ? "method " + method.toUpperCase(Locale.ROOT) + " of " : "")
				+ ref.name() + " in " + s.label() + (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet."
				+ checks);
	}

	/** Objects one batch creates at most. */
	static final int MAX_BATCH = 20;

	/** Keys given once for a batch that apply to every entry without its own. */
	private static final List<String> BATCH_SHARED = List.of("package", "transport", "language", "system");

	/** The entries of a batch create with the shared keys filled in. */
	private static List<JsonObject> batchItems(JsonObject in) {
		JsonArray arr = Json.arr(in, "objects");
		if (arr == null || arr.isEmpty()) {
			throw new IllegalArgumentException("'objects' is empty.");
		}
		if (arr.size() > MAX_BATCH) {
			throw new IllegalArgumentException("At most " + MAX_BATCH + " objects per call; split the rest.");
		}
		for (String key : List.of("name", "type", "source")) {
			if (in.has(key)) {
				throw new IllegalArgumentException("Give '" + key + "' inside each entry of 'objects', not outside.");
			}
		}
		List<JsonObject> out = new ArrayList<>();
		for (JsonElement e : arr) {
			if (!e.isJsonObject()) {
				throw new IllegalArgumentException("Every entry of 'objects' is an object with name, type and description.");
			}
			JsonObject item = e.getAsJsonObject().deepCopy();
			item.remove("objects");
			for (String key : BATCH_SHARED) {
				String own = Json.str(item, key);
				if ((own == null || own.isBlank()) && in.has(key)) {
					item.add(key, in.get(key));
				}
			}
			out.add(item);
		}
		return out;
	}

	private ToolResult createBatch(JsonObject in, CancelToken cancel) throws IOException {
		List<JsonObject> items = batchItems(in);
		StringBuilder sb = new StringBuilder();
		JsonArray created = new JsonArray();
		for (int i = 0; i < items.size(); i++) {
			JsonObject item = items.get(i);
			if (cancel.isCancelled()) {
				return ToolResult.error(sb + "Cancelled; not created: " + names(items.subList(i, items.size())) + ".");
			}
			ToolResult r;
			try {
				r = create(item, cancel);
			} catch (IOException | IllegalArgumentException e) {
				r = ToolResult.error(e.getMessage());
			}
			if (r.isError()) {
				return ToolResult.error(sb + "Stopped at " + Json.str(item, "name") + ": " + r.content()
						+ (i + 1 < items.size() ? "\nNot created: " + names(items.subList(i + 1, items.size())) + "." : "")
						+ (created.isEmpty() ? "" : "\nThe objects above exist and are not activated."));
			}
			sb.append(r.content()).append("\n\n");
			JsonObject ref = new JsonObject();
			ref.addProperty("name", Json.str(item, "name"));
			ref.addProperty("type", AdtDdic.normalizeType(Json.str(item, "type")));
			created.add(ref);
		}
		if (!flag(in, "activate", true)) {
			return ToolResult.ok(sb + "Not activated; activate them together with adt_activate.");
		}
		JsonObject act = new JsonObject();
		act.add("objects", created);
		if (in.has("system")) {
			act.add("system", in.get("system"));
		}
		for (String key : List.of("run_unit_tests", "run_atc")) {
			if (in.has(key)) {
				act.add(key, in.get(key));
			}
		}
		ToolResult activated = activate(act, cancel);
		return activated.isError() ? ToolResult.error(sb + activated.content())
				: ToolResult.ok(sb + activated.content());
	}

	private static String names(List<JsonObject> items) {
		return String.join(", ", items.stream().map(o -> String.valueOf(Json.str(o, "name"))).toList());
	}

	private ToolResult create(JsonObject in, CancelToken cancel) throws IOException {
		if (Json.arr(in, "objects") != null) {
			return createBatch(in, cancel);
		}
		for (String key : List.of("name", "type", "description")) {
			if (Json.str(in, key) == null || Json.str(in, key).isBlank()) {
				return ToolResult.error("Give '" + key + "' (or several objects in 'objects').");
			}
		}
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String type = AdtDdic.normalizeType(Json.str(in, "type"));
		String name = Json.str(in, "name");
		String pkg = Json.str(in, "package");
		String transport = Json.str(in, "transport");
		boolean inGroup = Json.str(in, "group") != null && !Json.str(in, "group").isBlank();
		if ((pkg == null || pkg.isBlank()) && !(type.equals("FUNC") || type.equals("INCL") && inGroup
				|| type.equals("TABL/DTI"))) {
			return ToolResult.error("Give 'package', e.g. $TMP.");
		}
		if (type.equals("MSAG") && transport != null && !transport.isBlank()
				&& c.transport(transport, cancel).isEmpty()) {
			// some releases drop the messages silently when given a task instead of a request
			return ToolResult.error(transport.trim().toUpperCase(Locale.ROOT) + " is not a transport request. Message "
					+ "classes need the request number, not the number of a task (adt_transports).");
		}
		String processing = Json.str(in, "processing_type");
		String updateKind = Json.str(in, "update_task_kind");
		if (type.equals("FUNC") && processing != null && !List.of("normal", "rfc", "update").contains(processing)) {
			return ToolResult.error("processing_type is normal, rfc or update.");
		}
		if ("update".equals(processing) == (updateKind == null || updateKind.isBlank()) && type.equals("FUNC")
				&& processing != null) {
			return ToolResult.error("update_task_kind goes with processing_type update, and only with it.");
		}
		AdtServerDriven.Type sdo = AdtServerDriven.type(type);
		if (sdo != null) {
			return createServerDriven(s, c, sdo, in, cancel);
		}
		String catalog = AdtApiCatalog.type(type);
		if (catalog != null) {
			JsonObject def = AdtApiCatalog.definition(catalog, Json.str(in, "source") == null ? "{}" : Json.str(in, "source"),
					true);
			String upper = name.trim().toUpperCase(Locale.ROOT);
			String pk = pkg.trim().toUpperCase(Locale.ROOT);
			String query = transport == null || transport.isBlank() ? "" : "?corrNr=" + AdtClient.enc(transport.trim());
			AdtObjectRef ref = c.create(new AdtDdic.CreateRequest(AdtApiCatalog.collection(catalog),
					AdtApiCatalog.createXml(catalog, upper, pk, Json.str(in, "description"), def), AdtApiCatalog.BLUES_V1,
					query, AdtApiCatalog.uri(catalog, upper), catalog), upper, pk, Json.str(in, "description"), cancel);
			String done = "Created " + upper + " (" + catalog + ") in package " + pk + " on " + s.label() + ".";
			if (!AdtApiCatalog.needsSave(catalog, def)) {
				return ToolResult.ok(done + " SAP saves it active.");
			}
			try {
				return ToolResult.ok(done + " " + saveCatalog(s, c, catalog, upper, ref.uri(), def, transport, cancel));
			} catch (AdtException e) {
				return ToolResult.error(done + " Setting the other fields failed: " + e.getMessage() + "\nRead it and "
						+ "write the fields with adt_write_source; do not create it again.");
			}
		}
		List<AdtBadi.Entry> badis = type.equals("ENHO") ? badisToCreate(c, name, in, cancel) : List.of();
		String language = Json.str(in, "language");
		AdtDdic.CreateRequest req = AdtDdic.create(type, name, Json.str(in, "description"), pkg, transport,
				language == null || language.isBlank() ? s.language() : language, s.user(), in);
		List<AdtDdic.Message> messages = type.equals("MSAG") ? AdtDdic.messages(in) : List.of();
		AdtObjectRef ref = c.create(req, name, pkg, Json.str(in, "description"), cancel);
		String source = Json.str(in, "source");
		boolean written = source != null && !source.isBlank() && !AdtDdic.METADATA_ONLY.contains(type);
		if (type.equals("FUNC") && written) {
			source = AdtDdic.stripParameterComments(source);
		}
		StringBuilder notes = new StringBuilder();
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			// SAP stores only a shell for these on the POST; the metadata follows with a PUT
			String lang = AdtDdic.language(language == null || language.isBlank() ? s.language() : language);
			switch (type) {
			case "DTEL", "TTYP" -> AdtClient.writeMetadata(session, ref.uri(), req.body(),
					type.equals("DTEL") ? AdtDdic.DATAELEMENT_TYPE : AdtDdic.TABLETYPE_TYPE, transport, cancel);
			case "MSAG" -> {
				if (!messages.isEmpty()) {
					AdtClient.writeMetadata(session, ref.uri(), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
							+ AdtDdic.messageClassXml(ref.name(), Json.str(in, "description"),
									pkg.trim().toUpperCase(Locale.ROOT), lang, messages),
							AdtDdic.MESSAGECLASS_TYPE, transport, cancel);
					notes.append(" ").append(messages.size()).append(" messages written.");
				}
			}
			case "SKTD" -> {
				if (source != null && !source.isBlank()) {
					try {
						String markdown = source;
						AdtClient.writeLocked(session, ref.uri(), transport, cancel,
								envelope -> AdtKtd.rewrite(envelope, markdown), ref.uri(), AdtKtd.TYPE);
					} catch (AdtException e) {
						return ToolResult.error("Created " + ref.name() + " (SKTD) on " + s.label() + ", but writing its "
								+ "documentation failed, so it exists empty: " + e.getMessage() + "\nWrite it with "
								+ "adt_write_source, or remove the object with adt_delete_object.");
					}
					notes.append(" Documentation written.");
				}
			}
			case "ENHO" -> {
				if (!badis.isEmpty()) {
					try {
						AdtClient.writeMetadata(session, ref.uri(), AdtBadi.xml(ref.name(), Json.str(in, "description"),
								pkg.trim().toUpperCase(Locale.ROOT), lang, s.user(), null,
								Json.str(in, "enhancement_spot").trim().toUpperCase(Locale.ROOT), badis),
								AdtBadi.ENHO_TYPE, transport, cancel);
					} catch (AdtException e) {
						return ToolResult.error("Created " + ref.name() + " (ENHO) on " + s.label() + ", but saving its "
								+ "BAdI implementations failed, so it exists without them: " + e.getMessage()
								+ "\nAdd them with adt_write_metadata, or remove the object with adt_delete_object.");
					}
					notes.append(" ").append(badis.size()).append(" BAdI implementations written.");
				}
			}
			case "FUNC" -> {
				if (processing != null && !processing.equals("normal")) {
					String meta = c.readMetadata(ref.uri() + "?version=inactive", cancel);
					AdtClient.writeMetadata(session, ref.uri(),
							AdtDdic.withProcessingType(meta, processing, updateKind), AdtDdic.FUNCTION_MODULE_TYPE,
							transport, cancel);
					String stored = AdtDdic.processingType(c.readMetadata(ref.uri() + "?version=inactive", cancel));
					notes.append(stored.equals(processing) ? " Processing type " + processing + "."
							: " SAP kept processing type " + stored + " instead of " + processing
									+ "; set it in the function module's properties.");
				}
			}
			default -> {
				// nothing to add
			}
			}
			if (written) {
				try {
					AdtClient.writeSource(session, ref.uri(), null, source, transport, cancel);
				} catch (AdtException e) {
					return ToolResult.error("Created " + ref.name() + " (" + type + ") on " + s.label()
							+ ", but writing its source failed, so it exists empty and inactive: " + e.getMessage()
							+ "\nWrite the source with adt_write_source, or remove the object with adt_delete_object.");
				}
			}
		} finally {
			c.invalidate(ref.uri());
			inactive.remove(s.destinationId());
		}
		String where = type.equals("FUNC") || type.equals("INCL") && inGroup
				? "function group " + Json.str(in, "group").trim().toUpperCase(Locale.ROOT)
				: "package " + pkg.trim().toUpperCase(Locale.ROOT);
		String checks = !written ? ""
				: AdtDdic.ABAP_SOURCE.contains(type)
						? checksAfterWrite(c, ref.uri(), source, false, lintTarget(s, c, cancel), null, cancel)
						: syntaxAfterWrite(c, ref.uri(), cancel)
								+ (type.equals("DDLS") ? cdsChecks(source, lintTarget(s, c, cancel)) : "");
		return ToolResult.ok("Created " + ref.name() + " (" + type + ") in " + where + " on " + s.label() + "."
				+ notes + (type.equals("MSAG") ? "" : " Not activated yet.") + checks);
	}

	/** Changes DDIC metadata or the messages of a message class, keeping all fields not given. */
	private ToolResult writeMetadata(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		String type = AdtDdic.normalizeType(Json.str(in, "type"));
		if (type.equals("ENHO")) {
			return writeBadis(s, c, in, cancel);
		}
		if (type.equals("TABL/DTT")) {
			return writeTableSettings(s, c, in, cancel);
		}
		if (!List.of("DTEL", "DOMA", "TTYP", "MSAG", "ENQU").contains(type)) {
			return ToolResult.error("adt_write_metadata changes DTEL, DOMA, TTYP, MSAG, ENQU, ENHO and TABL/DTT "
					+ "(technical settings); use adt_write_source for source-based objects.");
		}
		String name = Json.str(in, "name").trim().toUpperCase(Locale.ROOT);
		String uri = AdtDdic.objectUri(type, name, null);
		String current = c.readMetadata(uri, cancel);
		AdtDdic.Header h = AdtDdic.header(current);
		String description = Json.str(in, "description") == null ? h.description() : Json.str(in, "description");
		String lang = AdtDdic.language(h.language().isEmpty() ? s.language() : h.language());
		String body;
		String contentType;
		String summary;
		List<String> removed = new ArrayList<>();
		switch (type) {
		case "DTEL" -> {
			body = AdtDdic.dataElementXml(name, description, h.pkg(), lang, null,
					AdtDdic.dataElementFields(in, AdtDdic.parseDataElement(current)));
			contentType = AdtDdic.DATAELEMENT_TYPE;
			summary = "data element";
		}
		case "DOMA" -> {
			body = AdtDdic.domainXml(name, description, h.pkg(), lang, null,
					AdtDdic.domainFields(in, AdtDdic.parseDomain(current)));
			contentType = AdtDdic.DOMAIN_TYPE;
			summary = "domain";
		}
		case "TTYP" -> {
			String rowType = Json.str(in, "row_type");
			if (rowType == null || rowType.isBlank()) {
				return ToolResult.error("Give 'row_type'; it is the only table type field Bella changes.");
			}
			body = AdtDdic.updateTableTypeXml(current, description, rowType, Json.str(in, "row_type_kind"));
			contentType = AdtDdic.TABLETYPE_TYPE;
			summary = "table type";
		}
		case "ENQU" -> {
			AdtLockObject.Stored lock = AdtLockObject.parse(current);
			body = AdtLockObject.xml(name, description, h.pkg(), lang, null,
					AdtLockObject.merged(lock.definition(), in));
			contentType = AdtLockObject.TYPE;
			summary = "lock object";
		}
		default -> {
			AdtDdic.MessageClass mc = AdtDdic.parseMessageClass(current);
			List<String> remove = new ArrayList<>();
			JsonArray arr = Json.arr(in, "remove_numbers");
			if (arr != null) {
				arr.forEach(e -> remove.add(e.getAsString().trim()));
			}
			List<AdtDdic.Message> merged = AdtDdic.mergeMessages(mc.messages(), AdtDdic.messages(in), remove);
			List<AdtDdic.Message> deleted = AdtDdic.removedMessages(mc.messages(), merged);
			body = AdtDdic.messageClassXml(name, description, h.pkg(), lang, merged, deleted);
			contentType = AdtDdic.MESSAGECLASS_TYPE;
			summary = "message class (" + merged.size() + " messages" + (deleted.isEmpty() ? "" : ", "
					+ deleted.size() + " deleted") + ")";
			deleted.forEach(m -> removed.add(m.number()));
		}
		}
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeMetadata(session, uri, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + body,
					contentType, Json.str(in, "transport"), cancel);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		String saved = "Saved the " + summary + " " + name + " in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")");
		if (!removed.isEmpty()) {
			// sent as deletedmessages; checked, so a system that still keeps them is not reported as done
			List<String> kept = new ArrayList<>();
			try {
				for (AdtDdic.Message m : AdtDdic.parseMessageClass(c.readMetadata(uri, cancel)).messages()) {
					if (removed.contains(m.number())) {
						kept.add(m.number());
					}
				}
			} catch (IOException | RuntimeException e) {
				// the save went through; only the check failed
				return ToolResult.ok(saved + ". Could not check whether SAP deleted the messages "
						+ String.join(", ", removed) + ": " + e.getMessage() + " Read the message class to make sure.");
			}
			if (!kept.isEmpty()) {
				return ToolResult.error(saved + ", but SAP kept the messages " + String.join(", ", kept)
						+ " although they were sent as deleted. Delete them in SE91.");
			}
		}
		return ToolResult.ok(saved + (type.equals("MSAG") ? "." : ". Not activated yet."));
	}

	/**
	 * The BAdI implementations of a new enhancement implementation, checked
	 * against its spot before anything is created: SAP refuses a customer
	 * implementation of an SAP-internal spot only after leaving an entry in the
	 * object directory that ADT cannot delete (ARC-1, 8.16).
	 */
	private static List<AdtBadi.Entry> badisToCreate(AdtClient c, String name, JsonObject in, CancelToken cancel)
			throws IOException {
		String spotName = Json.str(in, "enhancement_spot");
		if (spotName == null || spotName.isBlank()) {
			throw new AdtException(400, "Give 'enhancement_spot', the spot whose BAdIs are implemented "
					+ "(adt_read_source type ENHS lists its BAdIs).");
		}
		List<AdtBadi.Input> inputs = AdtBadi.inputs(in);
		AdtBadi.Spot spot = spot(c, spotName, cancel);
		if (spot.internal() && name.trim().toUpperCase(Locale.ROOT).matches("[ZY].*")) {
			throw new AdtException(400, "Enhancement spot " + spot.name() + " is SAP-internal; SAP allows no "
					+ "implementation of it in the customer namespace. Nothing was created.");
		}
		return inputs == null ? List.of() : AdtBadi.created(inputs, spot);
	}

	private static AdtBadi.Spot spot(AdtClient c, String name, CancelToken cancel) throws IOException {
		String spot = name.trim().toUpperCase(Locale.ROOT);
		String xml;
		try {
			xml = c.readMetadata(AdtBadi.spotUri(spot), AdtBadi.SPOT_TYPE, cancel);
		} catch (AdtException e) {
			if (e.status() == 404) {
				throw new AdtException(404, "There is no enhancement spot " + spot + " (BAdI spot, ENHS) on this system.");
			}
			throw e;
		}
		AdtBadi.Spot parsed = AdtBadi.parseSpot(xml);
		return parsed.name().isEmpty() ? new AdtBadi.Spot(spot, parsed.pkg(), parsed.internal(), parsed.badis()) : parsed;
	}

	/**
	 * Changes the given technical settings of a table under its lock; SAP's
	 * document is read in the locked session (with {@code version=inactive},
	 * so another user's pending change is not lost) and only those fields are
	 * replaced.
	 */
	private ToolResult writeTableSettings(AdtSystem s, AdtClient c, JsonObject in, CancelToken cancel)
			throws IOException {
		String table = requiredName(in).toUpperCase(Locale.ROOT);
		if (!AdtTableSettings.changes(in)) {
			return ToolResult.error("Give at least one of data_class, size_category, logging, buffering_allowed, "
					+ "buffering_type, buffering_key_fields, load_unit.");
		}
		String uri = AdtTableSettings.uri(table);
		String[] version = new String[1];
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeLocked(session, uri, Json.str(in, "transport"), cancel, before -> {
				version[0] = AdtTableSettings.parse(before).version();
				return AdtTableSettings.patched(before, in);
			}, AdtTableSettings.readUri(table), AdtTableSettings.TYPE);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		return ToolResult.ok("Saved the technical settings of " + table + " in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet; "
				+ ("new".equals(version[0]) ? "they are activated with the table (type TABL)."
						: "activate them with type TABL/DTT."));
	}

	/** Why the BAdI implementations of {@code stored} cannot be changed as asked, or null. */
	private static String badiRefusal(String name, AdtBadi.Stored stored, JsonObject in) {
		if (!stored.technology().isEmpty() && !stored.technology().equals("BADI_IMPL")) {
			return name + " is a " + stored.technology() + " enhancement; Bella changes only BAdI implementations.";
		}
		String spotGiven = Json.str(in, "enhancement_spot");
		if (spotGiven != null && !spotGiven.isBlank() && !spotGiven.trim().equalsIgnoreCase(stored.spot())) {
			return "The enhancement spot of " + name + " is " + stored.spot() + " and cannot change; create a new "
					+ "enhancement implementation for " + spotGiven.trim().toUpperCase(Locale.ROOT) + ".";
		}
		return null;
	}

	/** Adds, changes or removes BAdI implementations, keeping what SAP stores beyond the given fields. */
	private ToolResult writeBadis(AdtSystem s, AdtClient c, JsonObject in, CancelToken cancel) throws IOException {
		String name = requiredName(in).toUpperCase(Locale.ROOT);
		String uri = AdtBadi.uri(name);
		AdtBadi.Stored first = AdtBadi.parse(c.readMetadata(uri, AdtBadi.ENHO_TYPE, cancel));
		String refused = badiRefusal(name, first, in);
		if (refused != null) {
			return ToolResult.error(refused);
		}
		List<AdtBadi.Input> inputs = AdtBadi.inputs(in);
		List<String> remove = new ArrayList<>();
		JsonArray arr = Json.arr(in, "remove_implementations");
		if (arr != null) {
			for (JsonElement e : arr) {
				if (!e.isJsonPrimitive()) {
					return ToolResult.error("'remove_implementations' lists the names of BAdI implementations as "
							+ "strings, e.g. [\"ZIMPL_ORDERS\"]. Nothing was changed.");
				}
				remove.add(e.getAsString().trim().toUpperCase(Locale.ROOT));
			}
		}
		// the spot cannot change, so its definition may be read before the lock
		AdtBadi.Spot spot = inputs == null || inputs.isEmpty() ? new AdtBadi.Spot(first.spot(), "", false, Map.of())
				: spot(c, first.spot(), cancel);
		List<List<AdtBadi.Entry>> written = new ArrayList<>();
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			// merged into what SAP holds under the lock, so a change saved in between is kept
			tr = AdtClient.writeLocked(session, uri, Json.str(in, "transport"), cancel, current -> {
				AdtBadi.Stored stored = AdtBadi.parse(current);
				String changed = badiRefusal(name, stored, in);
				if (changed != null) {
					throw new AdtException(409, changed);
				}
				List<AdtBadi.Entry> merged = inputs == null && remove.isEmpty() ? stored.entries()
						: AdtBadi.merged(stored, inputs == null ? List.of() : inputs, remove, spot);
				written.add(merged);
				String description = Json.str(in, "description") == null ? stored.description()
						: Json.str(in, "description");
				return AdtBadi.xml(name, description, stored.pkg(),
						AdtDdic.language(stored.language().isEmpty() ? s.language() : stored.language()), null,
						stored.languageVersion(), stored.spot(), merged);
			}, uri, AdtBadi.ENHO_TYPE);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		List<AdtBadi.Entry> entries = written.get(written.size() - 1);
		return ToolResult.ok("Saved the BAdI implementations of " + name + " (" + String.join(", ",
				entries.stream().map(AdtBadi.Entry::name).toList()) + (entries.isEmpty() ? "none" : "") + ") in "
				+ s.label() + (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet.");
	}

	/**
	 * Creates a server-driven object: POST of its metadata, then its source.
	 * The source is checked before the POST, so a malformed one leaves nothing
	 * behind. Application log objects are active at once.
	 */
	private ToolResult createServerDriven(AdtSystem s, AdtClient c, AdtServerDriven.Type t, JsonObject in,
			CancelToken cancel) throws IOException {
		String name = Json.str(in, "name").trim().toUpperCase(Locale.ROOT);
		String pkg = Json.str(in, "package") == null ? "" : Json.str(in, "package").trim().toUpperCase(Locale.ROOT);
		if (t.code().equals("TABL/DTI")) {
			// an index belongs to the package of its table
			String table = c.packageOf(AdtTableIndex.tableUri(name), cancel);
			if (!pkg.isEmpty() && !pkg.equals(table)) {
				return ToolResult.error("An index belongs to the package of its table, " + table + ", not " + pkg
						+ ". Leave 'package' out. Nothing was created.");
			}
			pkg = table;
		}
		String transport = Json.str(in, "transport");
		String source = Json.str(in, "source");
		boolean hasSource = source != null && !source.isBlank();
		if (t.code().equals("APLO") && name.length() > 20) {
			return ToolResult.error("Application log objects have at most 20 characters. Nothing was created.");
		}
		String schemaNote = "";
		if (hasSource) {
			AdtServerDriven.checkSource(t, source);
			schemaNote = AdtServerDriven.checkSchema(c, t, t.collection() + "/$new", name, source, cancel);
		}
		String body = AdtServerDriven.createXml(t, name, Json.str(in, "description"), pkg, source);
		String query = transport == null || transport.isBlank() ? "" : "?corrNr=" + AdtClient.enc(transport.trim());
		AdtObjectRef ref;
		try {
			ref = c.create(new AdtDdic.CreateRequest(t.collection(), body, t.metadataType(), query,
					AdtServerDriven.uri(t, name), t.code()), name, pkg, Json.str(in, "description"), cancel);
		} catch (AdtException e) {
			if (e.status() == 404) {
				return ToolResult.error(AdtServerDriven.unavailable(t) + " Nothing was created.");
			}
			throw e;
		}
		String state = t.code().equals("APLO") ? " It is active (SAP activates application log objects on save)."
				: " Not activated yet.";
		if (hasSource) {
			try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
				AdtClient.writeSourceAs(session, ref.uri(), source, AdtServerDriven.sourceType(t), transport, cancel);
			} catch (AdtException e) {
				return ToolResult.error("Created " + name + " (" + t.code() + ") on " + s.label() + ", but writing its "
						+ "source failed: " + e.getMessage() + "\nRead it, then write the source with adt_write_source; "
						+ "do not create it again.");
			} finally {
				c.invalidate(ref.uri());
				inactive.remove(s.destinationId());
			}
		}
		return ToolResult.ok("Created " + name + " (" + t.code() + ", " + t.label() + ") in package " + pkg + " on "
				+ s.label() + "." + (hasSource ? " Source written." : "") + state
				+ (t.code().equals("NONT") ? " Activate its SAP object type (RONT) before a root node type." : "")
				+ schemaNote);
	}

	private ToolResult writeServerDriven(AdtSystem s, AdtClient c, AdtServerDriven.Type t, String name, String uri,
			JsonObject in, CancelToken cancel) throws IOException {
		String source = Json.str(in, "source");
		if (source == null || source.isBlank()) {
			return ToolResult.error("Give 'source', the " + (t.json() ? "AFF JSON" : "CDS source") + " of " + name + ".");
		}
		if (Json.str(in, "method") != null || Json.str(in, "include") != null) {
			return ToolResult.error(t.code() + " has one source; 'method' and 'include' do not apply.");
		}
		AdtServerDriven.checkSource(t, source);
		String schemaNote = AdtServerDriven.checkSchema(c, t, uri, name, source, cancel);
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeSourceAs(session, uri, source, AdtServerDriven.sourceType(t), Json.str(in, "transport"),
					cancel);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		return ToolResult.ok("Saved " + name + " (" + t.code() + ") in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")")
				+ (t.code().equals("APLO") ? ". Active at once." : ". Not activated yet.") + schemaNote);
	}

	/** The fields of an API package or assignment, set in SAP's document read under the lock; saved active. */
	private String saveCatalog(AdtSystem s, AdtClient c, String type, String name, String uri, JsonObject def,
			String transport, CancelToken cancel) throws IOException {
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			tr = AdtClient.writeLocked(session, uri, transport, cancel, xml -> AdtApiCatalog.apply(type, xml, def), uri,
					AdtApiCatalog.BLUES_V1);
		} finally {
			c.invalidate(uri);
		}
		return "Saved " + name.toUpperCase(Locale.ROOT) + " (" + type + ") in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + "; SAP saves it active.";
	}

	/** The Markdown of a knowledge transfer document, written into the envelope SAP returns. */
	private ToolResult writeKtd(AdtSystem s, AdtClient c, AdtObjectRef ref, String uri, JsonObject in,
			CancelToken cancel) throws IOException {
		String markdown = Json.str(in, "source");
		String tr;
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			// read under the lock, so a change saved in between is not overwritten
			tr = AdtClient.writeLocked(session, uri, Json.str(in, "transport"), cancel,
					envelope -> AdtKtd.rewrite(envelope, markdown), uri, AdtKtd.TYPE);
		} finally {
			c.invalidate(uri);
			inactive.remove(s.destinationId());
		}
		return ToolResult.ok("Saved the knowledge transfer document " + ref.name() + " in " + s.label()
				+ (tr.isEmpty() ? "" : " (transport " + tr + ")") + ". Not activated yet.");
	}

	/** Syntax check of a saved source that Bella's style check does not understand (CDS, RAP, DDIC sources). */
	private static String syntaxAfterWrite(AdtClient c, String objectUri, CancelToken cancel) {
		try {
			return syntaxReport(c.syntaxCheck(objectUri, null, true, cancel));
		} catch (IOException | RuntimeException e) {
			return "\n\nSyntax check could not run: " + e.getMessage();
		}
	}

	private ToolResult activate(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		List<AdtObjectRef> refs = new ArrayList<>();
		JsonArray objects = Json.arr(in, "objects");
		if (objects != null) {
			for (JsonElement e : objects) {
				JsonObject o = e.getAsJsonObject();
				refs.add(c.resolve(Json.str(o, "name"), Json.str(o, "type"), cancel));
			}
		}
		if (refs.isEmpty()) {
			return ToolResult.error("No objects given.");
		}
		for (AdtObjectRef r : refs) {
			if (r.uri().startsWith(AdtTableSettings.COLLECTION + "/") && "new".equals(settingsVersion(c, r, cancel))) {
				return ToolResult.error("The technical settings of " + r.name() + " are new; SAP activates them only "
						+ "with the table's first activation. Activate " + r.name() + " with type TABL.");
			}
		}
		try {
			// written texts stay inactive until their pool is activated, which activating the program does not do
			for (AdtObjectRef pool : c.inactiveTextPools(refs, cancel)) {
				if (refs.stream().noneMatch(r -> r.uri().equalsIgnoreCase(pool.uri()))) {
					refs.add(pool);
				}
			}
		} catch (IOException e) {
			Log.warn("adt", "inactive text pools not read: " + e.getMessage());
		}
		List<AdtClient.Message> msgs;
		try {
			msgs = c.activate(refs, cancel);
		} finally {
			refs.forEach(r -> c.invalidate(AdtObjectRef.objectUri(r.uri())));
			inactive.remove(s.destinationId());
		}
		boolean errors = msgs.stream().anyMatch(m -> m.severity().equals("Error"));
		String names = String.join(", ", refs.stream()
				.map(r -> AdtClient.TEXT_POOL.equals(r.type()) ? "text pool of " + r.name() : r.name()).toList());
		if (errors) {
			StringBuilder diag = new StringBuilder();
			for (AdtObjectRef r : refs) {
				diag.append(tablDiagnostic(c, r, msgs, cancel));
			}
			return ToolResult.error("Activation failed for " + names + ":\n" + format(msgs) + diag);
		}
		for (AdtObjectRef r : refs) {
			if (!r.uri().startsWith(AdtTableIndex.COLLECTION + "/")) {
				continue;
			}
			// 7.58 reports a failed unique index on duplicate data only as a warning and marks it active (ARC-1)
			if (msgs.stream().anyMatch(m -> m.severity().equals("Warning") && about(m, r, refs))) {
				return ToolResult.error("The activation of index " + r.name() + " returned warnings, so whether the "
						+ "database index exists is not confirmed; it may still be marked active. Check it in ADT before "
						+ "retrying:\n" + format(msgs));
			}
			String v = indexVersion(c, r, cancel);
			if (!"active".equals(v)) {
				return ToolResult.error("SAP reported no error, but index " + r.name() + " is "
						+ (v == null ? "in an unknown state" : "still " + v) + " after the activation.");
			}
		}
		for (AdtObjectRef r : refs) {
			// some releases cancel a settings activation with only a warning (ARC-1, BTP)
			String v = r.uri().startsWith(AdtTableSettings.COLLECTION + "/") ? settingsVersion(c, r, cancel) : "active";
			if (!"active".equals(v)) {
				return ToolResult.error("SAP reported no error, but the technical settings of " + r.name() + " are "
						+ (v == null ? "in an unknown state" : "still " + v) + " after the activation"
						+ (msgs.isEmpty() ? "." : ":\n" + format(msgs)));
			}
		}
		String done = "Activated " + names + " on " + s.label() + (msgs.isEmpty() ? "." : ":\n" + format(msgs));
		boolean test = in.has("run_unit_tests") && in.get("run_unit_tests").isJsonPrimitive()
				&& in.get("run_unit_tests").getAsBoolean();
		boolean atc = in.has("run_atc") && in.get("run_atc").isJsonPrimitive() && in.get("run_atc").getAsBoolean();
		return ToolResult.ok(done + (test ? "\n\n" + unitTestsAfterActivation(c, refs, cancel) : "")
				+ (atc ? "\n\n" + atcAfterActivation(c, refs, cancel) : ""));
	}

	private static final Pattern TABL_URI = Pattern.compile("(?i)/sap/bc/adt/ddic/(tables|structures)/[^/?#]+");
	private static final Pattern START_COLUMN = Pattern.compile("#start=\\d+,(\\d+)");

	/**
	 * After a failed activation of a table or structure, SAP's check of the
	 * inactive version: the activation of a component with a missing type only
	 * says that the nametab cannot be generated, the check names the field with
	 * line and column (as ARC-1). Messages the activation already reported are
	 * left out; empty when the check adds nothing, a note when it cannot run.
	 */
	static String tablDiagnostic(AdtClient c, AdtObjectRef r, List<AdtClient.Message> activation, CancelToken cancel) {
		if (!TABL_URI.matcher(r.uri()).matches()) {
			return "";
		}
		List<AdtClient.Message> check;
		try {
			check = c.syntaxCheck(r.uri(), null, true, cancel);
		} catch (IOException e) {
			return "Note: the DDIC check of the inactive " + r.name()
					+ " could not run, so only the activation messages above are available.\n";
		}
		Set<String> reported = new HashSet<>();
		activation.forEach(m -> reported.add(normalized(m.text())));
		Set<String> seen = new LinkedHashSet<>();
		for (AdtClient.Message m : check) {
			String text = normalized(m.text());
			if (!m.severity().equals("Error") || text.isEmpty() || reported.contains(text)) {
				continue;
			}
			Matcher col = START_COLUMN.matcher(m.uri() == null ? "" : m.uri());
			String at = m.line() <= 0 ? "" : col.find() ? "[line " + m.line() + ", column " + col.group(1) + "] "
					: "[line " + m.line() + "] ";
			seen.add("- " + at + m.text().trim());
		}
		return seen.isEmpty() ? "" : "DDIC check of the inactive " + r.name() + ":\n" + String.join("\n", seen) + "\n";
	}

	private static String normalized(String text) {
		return text == null ? "" : text.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
	}

	/**
	 * Whether a message of an activation may be about {@code r}: it points to
	 * it, to no object, or to none of the other activated objects.
	 */
	static boolean about(AdtClient.Message m, AdtObjectRef r, List<AdtObjectRef> refs) {
		String u = sameUri(m.uri());
		if (u.isEmpty() || u.equals(sameUri(r.uri()))) {
			return true;
		}
		return refs.stream().noneMatch(o -> o != r && u.equals(sameUri(o.uri())));
	}

	/** The object URI without query, fragment or source path, for comparing. */
	private static String sameUri(String uri) {
		if (uri == null || uri.isBlank()) {
			return "";
		}
		String u = uri.trim();
		int q = u.indexOf('?');
		if (q >= 0) {
			u = u.substring(0, q);
		}
		return AdtObjectRef.objectUri(u).replace("%7E", "~").replace("%7e", "~").toLowerCase(Locale.ROOT);
	}

	/** Version of an index after an activation, {@code null} if it cannot be read. */
	private static String indexVersion(AdtClient c, AdtObjectRef ref, CancelToken cancel) {
		try {
			return AdtXml.attr(AdtXml.parse(c.readMetadata(ref.uri() + "?version=inactive",
					"application/vnd.sap.adt.blues.v1+xml", cancel)).getDocumentElement(), "version");
		} catch (IOException e) {
			return null;
		}
	}

	/** Version of a table's technical settings (active, inactive, new), {@code null} if it cannot be read. */
	private static String settingsVersion(AdtClient c, AdtObjectRef ref, CancelToken cancel) {
		try {
			return AdtTableSettings.parse(c.readMetadata(AdtTableSettings.readUri(ref.name()), AdtTableSettings.TYPE,
					cancel)).version();
		} catch (IOException e) {
			return null;
		}
	}

	/** One ATC run over the activated objects, with what to do about the findings. */
	private static String atcAfterActivation(AdtClient c, List<AdtObjectRef> refs, CancelToken cancel) {
		try {
			List<AdtClient.Message> msgs = c.atcCheck(
					refs.stream().map(r -> AdtObjectRef.objectUri(r.uri())).toList(), null, cancel);
			String note = c.atcNote().isEmpty() ? "" : c.atcNote() + "\n";
			if (msgs.isEmpty()) {
				return note + "ATC: no findings.";
			}
			return note + "ATC findings:\n" + formatAtc(msgs, refs.size() > 1)
					+ "Fix priority 1 and 2 findings now, then save, activate and check again; fix priority 3 where it "
					+ "is simple. For each finding you leave, tell the developer why (e.g. a false positive that needs "
					+ "an exemption)." + QUICKFIX_HINT;
		} catch (IOException e) {
			return "ATC could not run: " + e.getMessage();
		}
	}

	/** Object types that can hold ABAP Unit tests. */
	private static final List<String> TESTABLE = List.of("CLAS", "PROG", "FUGR");

	private static String unitTestsAfterActivation(AdtClient c, List<AdtObjectRef> refs, CancelToken cancel) {
		List<String> uris = new ArrayList<>();
		for (AdtObjectRef r : refs) {
			String type = r.type() == null ? "" : r.type().toUpperCase(Locale.ROOT);
			if (TESTABLE.stream().anyMatch(type::startsWith)) {
				uris.add(AdtObjectRef.objectUri(r.uri()));
			}
		}
		if (uris.isEmpty()) {
			return "ABAP Unit: none of the activated objects can hold tests.";
		}
		try {
			return "ABAP Unit:\n" + c.runUnitTests(uris, cancel);
		} catch (IOException e) {
			return "ABAP Unit could not run: " + e.getMessage();
		}
	}

	/** Rows {@code adt_table_contents} returns at most. */
	static final int TABLE_MAX_ROWS = 1000;
	/** Characters a cell is cut to. */
	static final int TABLE_CELL_CHARS = 80;
	/** Characters a table result carries at most. */
	static final int TABLE_RESULT_CHARS = 40_000;

	private static final Pattern SQL_NAME = Pattern.compile("[A-Za-z/][A-Za-z0-9_/]*");
	/** {@code *} or column names, optionally with a table alias ({@code m~matnr}), separated by commas. */
	private static final Pattern SQL_COLUMNS = Pattern.compile(
			"\\*|[A-Za-z/][A-Za-z0-9_/]*(?:~[A-Za-z0-9_/]+)?(?:\\s*,\\s*[A-Za-z/][A-Za-z0-9_/]*(?:~[A-Za-z0-9_/]+)?)*");

	private ToolResult tableContents(JsonObject in, CancelToken cancel) throws IOException {
		switch (action(in)) {
		case "", "rows" -> {
			// below
		}
		case "long_text" -> {
			return longText(in, cancel);
		}
		case "application_log" -> {
			return ToolResult.ok(AdtAppLog.read(client(system(in)), Json.str(in, "log_number"),
					Json.integer(in, "max_rows", 50), Json.integer(in, "offset", 0), Json.str(in, "severities"), cancel));
		}
		default -> {
			return ToolResult.error("action is rows (default), long_text or application_log.");
		}
		}
		String sql = Json.str(in, "sql");
		if (sql == null || sql.isBlank()) {
			String table = Json.str(in, "table");
			if (table == null || !SQL_NAME.matcher(table.trim()).matches()) {
				return ToolResult.error("Give 'table' (a table or CDS view name) or a SELECT statement in 'sql'.");
			}
			String columns = Json.str(in, "columns");
			if (columns != null && !columns.isBlank() && !SQL_COLUMNS.matcher(columns.trim()).matches()) {
				return ToolResult.error("'columns' takes column names separated by commas (e.g. matnr, mtart); "
						+ "for expressions, joins or aliases write the whole statement in 'sql'.");
			}
			String where = Json.str(in, "where");
			sql = "SELECT " + (columns == null || columns.isBlank() ? "*" : columns.trim()) + " FROM "
					+ table.trim().toUpperCase(Locale.ROOT)
					+ (where == null || where.isBlank() ? "" : " WHERE " + where.trim());
		}
		int max = Math.max(1, Math.min(TABLE_MAX_ROWS, Json.integer(in, "max_rows", 100)));
		AdtSystem s = system(in);
		AdtClient.TableData data = client(s).tableContents(sql, max, cancel);
		return ToolResult.ok(formatTable(data, s.label()));
	}

	/** Saved SAPscript long texts: discover keys, read texts or search a phrase in them. */
	private ToolResult longText(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		AdtClient c = client(s);
		AdtClient.SystemInfo info = AdtSystemInfo.of(s.destinationId(), c, cancel).orElse(null);
		if (info != null && info.cloud()) {
			return ToolResult.error("Classic long texts are not read on ABAP Cloud systems; use a released API.");
		}
		String mode = Json.str(in, "mode") == null ? "" : Json.str(in, "mode").trim().toLowerCase(Locale.ROOT);
		try {
			AdtStoredText.Session session = new AdtStoredText.Session(c, s.client(), cancel);
			if (mode.equals("discover")) {
				String object = Json.str(in, "object");
				if (object == null || object.isBlank()) {
					return ToolResult.error("Give 'object' (the text object, e.g. TEXT) and 'name_prefix'.");
				}
				int limit = Math.max(1, Math.min(50, Json.integer(in, "max_rows", 20)));
				List<AdtStoredText.Header> found = session.discover(object, Json.str(in, "name_prefix"),
						blankToNull(Json.str(in, "id")), blankToNull(Json.str(in, "language")), limit);
				if (found.isEmpty()) {
					return ToolResult.ok("No saved long texts of object " + object.trim() + " start with that name.");
				}
				StringBuilder sb = new StringBuilder("Saved long texts (object / name / ID / language):\n");
				found.stream().limit(limit).forEach(h -> sb.append("- ").append(h.key().describe())
						.append(AdtStoredText.unpad(h.title()).isEmpty() ? "" : " – " + AdtStoredText.unpad(h.title()))
						.append(", ").append(h.storedLines()).append(" lines")
						.append(h.reference() == null ? "" : ", refers to " + h.reference().describe()).append('\n'));
				sb.append(found.size() > limit ? "There are more; give a longer 'name_prefix'."
						: "Read them with mode 'read' and these keys.");
				return ToolResult.ok(sb.toString());
			}
			if (!mode.equals("read") && !mode.equals("search")) {
				return ToolResult.error("'mode' is discover, read or search.");
			}
			JsonArray keys = Json.arr(in, "keys");
			if (keys == null || keys.isEmpty() || keys.size() > AdtStoredText.MAX_KEYS) {
				return ToolResult.error("Give 1 to " + AdtStoredText.MAX_KEYS + " 'keys' as {object, name, id, language}.");
			}
			String phrase = Json.str(in, "phrase");
			if (mode.equals("search") && (phrase == null || phrase.isEmpty() || phrase.length() > 200)) {
				return ToolResult.error("Give 'phrase' (1 to 200 characters).");
			}
			StringBuilder sb = new StringBuilder();
			int lines = 0;
			int matches = 0;
			for (JsonElement e : keys) {
				if (!e.isJsonObject()) {
					return ToolResult.error("Each key is {object, name, id, language}.");
				}
				JsonObject k = e.getAsJsonObject();
				AdtStoredText.Text text;
				try {
					AdtStoredText.Key key = AdtStoredText.key(Json.str(k, "object"), Json.str(k, "name"),
							Json.str(k, "id"), Json.str(k, "language"));
					text = session.read(key);
				} catch (AdtStoredText.TextReadException ex) {
					if (ex.code == AdtStoredText.Code.LIMIT_EXCEEDED) {
						throw ex;
					}
					sb.append(Json.str(k, "object")).append(" / ").append(Json.str(k, "name")).append(" / ")
							.append(Json.str(k, "id")).append(" / ").append(Json.str(k, "language")).append(": ")
							.append(ex.code).append(", ").append(ex.getMessage()).append(". ").append(ex.code.hint)
							.append("\n\n");
					continue;
				}
				lines += text.lines().size();
				if (lines > AdtStoredText.MAX_LINES) {
					return ToolResult.error("More than " + AdtStoredText.MAX_LINES + " lines; ask for fewer texts.");
				}
				if (mode.equals("read")) {
					sb.append(AdtStoredText.format(text)).append('\n');
					continue;
				}
				for (int i = 0; i < text.lines().size() && matches < 50; i++) {
					AdtStoredText.Line l = text.lines().get(i);
					if (l.text().contains(phrase)) {
						matches++;
						sb.append(text.requested().describe()).append(" line ").append(i + 1).append(": ")
								.append(l.format()).append("| ").append(l.text()).append('\n');
					}
				}
			}
			if (mode.equals("search")) {
				sb.insert(0, matches == 0 ? "'" + phrase + "' is in none of the given texts (literal, case-sensitive).\n"
						: matches + (matches == 50 ? "+" : "") + " lines with '" + phrase + "':\n");
			}
			return ToolResult.ok(sb.toString().strip());
		} catch (AdtStoredText.TextReadException e) {
			return ToolResult.error(e.code + ": " + e.getMessage() + ". " + e.code.hint);
		} catch (AdtException e) {
			if (e.status() == 404) {
				return ToolResult.error("This system's data preview cannot run the long-text query (HTTP 404); "
						+ "there is no other route. This does not mean the text is missing.");
			}
			throw e;
		}
	}

	private static String blankToNull(String s) {
		return s == null || s.isBlank() ? null : s;
	}

	/** Launchpad customizing: one request per call in one session. */
	private ToolResult flpManage(JsonObject in, CancelToken cancel) throws IOException {
		AdtSystem s = system(in);
		String action = action(in);
		AdtFlp.request(action, in); // checks the fields before a session is opened
		try (AdtTransport.Session session = backend.stateful(s.destinationId())) {
			return ToolResult.ok(AdtFlp.send(session, action, in, cancel));
		}
	}

	/** Markdown table with cells cut and pipes escaped, and how many rows the statement found. */
	static String formatTable(AdtClient.TableData data, String system) {
		if (data.rows().isEmpty()) {
			return "No rows found on " + system + "."
					+ (data.columns().isEmpty() ? "" : " Columns: " + String.join(", ", data.columns()));
		}
		StringBuilder sb = new StringBuilder();
		sb.append(data.rows().size()).append(data.totalRows() > data.rows().size() ? " of " + data.totalRows() : "")
				.append(" rows from ").append(system).append(":\n\n| ").append(String.join(" | ", data.columns()))
				.append(" |\n|").append("---|".repeat(data.columns().size())).append('\n');
		int shown = 0;
		for (List<String> row : data.rows()) {
			StringBuilder line = new StringBuilder("|");
			for (String cell : row) {
				String v = cell.replace("|", "\\|").replace('\n', ' ').strip();
				line.append(' ').append(v.length() > TABLE_CELL_CHARS ? v.substring(0, TABLE_CELL_CHARS) + "…" : v)
						.append(" |");
			}
			if (sb.length() + line.length() > TABLE_RESULT_CHARS) {
				sb.append("… ").append(data.rows().size() - shown)
						.append(" more rows not shown; select fewer columns or rows.\n");
				break;
			}
			sb.append(line).append('\n');
			shown++;
		}
		return sb.toString();
	}

	/** Write tools whose objects the check at the end of a chat turn looks at. */
	private static final Set<String> TURN_CHECKED = Set.of("adt_write_source", "adt_create_object", "adt_edit_code",
			"adt_write_metadata");
	/** Objects one turn check looks at at most; the rest is left to the model's own checks. */
	static final int MAX_TURN_CHECKED = 10;
	/** Syntax errors listed per object; the model reads the rest with adt_syntax_check. */
	private static final int MAX_TURN_ERRORS = 3;

	/**
	 * Syntax errors of the objects the turn saved and, where the chat mode
	 * expects it, objects still not activated. Asks SAP afresh, so fixes and
	 * activations later in the turn count, and an object deleted again is
	 * skipped.
	 */
	@Override
	public List<String> openWork(List<Write> writes, boolean activation, CancelToken cancel) {
		Map<String, Map<String, JsonObject>> bySystem = new java.util.LinkedHashMap<>();
		int count = 0;
		for (Write w : writes) {
			if (!TURN_CHECKED.contains(w.remoteName())) {
				continue;
			}
			List<JsonObject> items;
			try {
				items = w.input().has("objects") ? batchItems(w.input()) : List.of(w.input());
			} catch (IllegalArgumentException e) {
				continue;
			}
			for (JsonObject item : items) {
				String name = Json.str(item, "name");
				if (name == null || name.isBlank() || count >= MAX_TURN_CHECKED) {
					continue;
				}
				try {
					Map<String, JsonObject> objects = bySystem.computeIfAbsent(system(item).destinationId(),
							k -> new java.util.LinkedHashMap<>());
					if (objects.putIfAbsent(name.trim().toUpperCase(Locale.ROOT), item) == null) {
						count++;
					}
				} catch (IOException e) {
					Log.info("adt", "turn check skips " + name + ": " + e.getMessage());
				}
			}
		}
		List<String> open = new ArrayList<>();
		for (Map<String, JsonObject> objects : bySystem.values()) {
			if (cancel.isCancelled()) {
				break;
			}
			try {
				AdtSystem s = system(objects.values().iterator().next());
				AdtClient c = client(s);
				List<String> notActive = c.inactiveObjects(cancel);
				inactive.put(s.destinationId(), new Inactive(System.currentTimeMillis(), notActive));
				for (JsonObject item : objects.values()) {
					if (cancel.isCancelled()) {
						break;
					}
					open.addAll(openPoints(c, item, notActive, activation, cancel));
				}
			} catch (IOException | RuntimeException e) {
				Log.warn("adt", "turn check failed: " + e.getMessage());
			}
		}
		return open;
	}

	private List<String> openPoints(AdtClient c, JsonObject item, List<String> notActive, boolean activation,
			CancelToken cancel) {
		AdtObjectRef ref;
		try {
			ref = resolve(c, item, cancel);
		} catch (IOException | RuntimeException e) {
			// deleted again later in the turn, or not resolvable: nothing to report
			Log.info("adt", "turn check skips " + Json.str(item, "name") + ": " + e.getMessage());
			return List.of();
		}
		List<String> out = new ArrayList<>();
		boolean isInactive = notActive.contains(ref.name().toUpperCase(Locale.ROOT));
		String kind = ref.type().replaceFirst("/.*", "");
		if (AdtDdic.ABAP_SOURCE.contains(kind)) {
			try {
				List<AdtClient.Message> errors = c
						.syntaxCheck(AdtObjectRef.objectUri(ref.uri()), null, isInactive, cancel).stream()
						.filter(m -> m.severity().equals("Error")).toList();
				if (!errors.isEmpty()) {
					StringBuilder sb = new StringBuilder(ref.name()).append(": ").append(errors.size())
							.append(errors.size() == 1 ? " syntax error (" : " syntax errors (");
					for (int i = 0; i < Math.min(MAX_TURN_ERRORS, errors.size()); i++) {
						sb.append(i == 0 ? "" : "; ").append(errors.get(i).format());
					}
					out.add(sb.append(errors.size() > MAX_TURN_ERRORS ? "; …)" : ")").toString());
				}
			} catch (IOException | RuntimeException e) {
				Log.info("adt", "turn check: no syntax check of " + ref.name() + ": " + e.getMessage());
			}
		}
		if (activation && isInactive) {
			out.add(ref.name() + ": saved but not activated");
		}
		return out;
	}

	private static String format(List<AdtClient.Message> msgs) {
		StringBuilder sb = new StringBuilder();
		for (AdtClient.Message m : msgs) {
			sb.append(m.format()).append('\n');
		}
		return sb.toString();
	}
}
