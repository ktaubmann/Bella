package de.kiliantaubmann.bella.core.adt;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * A repository object as ADT addresses it.
 *
 * @param uri         ADT URI without source suffix, e.g. {@code /sap/bc/adt/oo/classes/zcl_x}
 * @param name        object name
 * @param type        ADT type, e.g. {@code CLAS/OC}
 * @param packageName package, may be empty
 * @param description short text, may be empty
 */
public record AdtObjectRef(String uri, String name, String type, String packageName, String description) {

	/**
	 * URI path for an object of a main type ({@code CLAS}, {@code INTF},
	 * {@code PROG}, {@code DTEL}, …) or of {@code TABL/DT} and {@code TABL/DS};
	 * {@code null} when only a search can tell (bare {@code TABL}, function modules).
	 */
	public static String uriFor(String name, String type) {
		if (type == null) {
			return null;
		}
		String full = type.toUpperCase(Locale.ROOT);
		switch (full) {
		case "TABL/DT":
			return "/sap/bc/adt/ddic/tables/" + encodeName(name);
		case "TABL/DS":
			return "/sap/bc/adt/ddic/structures/" + encodeName(name);
		case "TABL/DTT":
			return "/sap/bc/adt/ddic/db/settings/" + encodeName(name); // technical settings of a table
		case "FUGR/FF", "FUNC":
			return null; // function modules live below their group; found by search
		default:
			break;
		}
		switch (full) {
		case "AUTH":
			return AdtSpecialObjects.authUri(name);
		case "FEATURE_TOGGLE", "FTG2":
			return AdtSpecialObjects.toggleUri(name);
		default:
			break;
		}
		AdtServerDriven.Type sdo = AdtServerDriven.type(full);
		if (sdo != null) {
			return AdtServerDriven.uri(sdo, name);
		}
		if (AdtApiCatalog.type(full) != null) {
			return AdtApiCatalog.uri(AdtApiCatalog.type(full), name);
		}
		String vit = switch (full.indexOf('/') > 0 ? full.substring(0, full.indexOf('/')) : full) {
		// classic DDIC views and transactions only answer on the generic workbench endpoint (as in ARC-1)
		case "VIEW" -> "viewdv";
		case "TRAN" -> "trant";
		default -> null;
		};
		if (vit != null) {
			return "/sap/bc/adt/vit/wb/object_type/" + vit + "/object_name/"
					+ URLEncoder.encode(name.toUpperCase(Locale.ROOT), StandardCharsets.UTF_8);
		}
		String main = full;
		int slash = main.indexOf('/');
		if (slash > 0) {
			main = main.substring(0, slash);
		}
		String base = switch (main) {
		case "CLAS" -> "/sap/bc/adt/oo/classes/";
		case "INTF" -> "/sap/bc/adt/oo/interfaces/";
		case "PROG" -> "/sap/bc/adt/programs/programs/";
		case "INCL" -> "/sap/bc/adt/programs/includes/";
		case "FUGR" -> "/sap/bc/adt/functions/groups/";
		case "DDLS" -> "/sap/bc/adt/ddic/ddl/sources/";
		case "DCLS" -> "/sap/bc/adt/acm/dcl/sources/";
		case "DDLX" -> "/sap/bc/adt/ddic/ddlx/sources/";
		case "BDEF" -> "/sap/bc/adt/bo/behaviordefinitions/";
		case "SRVD" -> "/sap/bc/adt/ddic/srvd/sources/";
		case "DTEL" -> "/sap/bc/adt/ddic/dataelements/";
		case "DOMA" -> "/sap/bc/adt/ddic/domains/";
		case "TTYP" -> "/sap/bc/adt/ddic/tabletypes/";
		case "MSAG" -> "/sap/bc/adt/messageclass/";
		case "ENQU" -> "/sap/bc/adt/ddic/lockobjects/sources/";
		case "SKTD" -> "/sap/bc/adt/documentation/ktd/documents/";
		default -> null;
		};
		return base == null ? null : base + encodeName(name);
	}

	/** Lower-cased and URL-encoded, so {@code /ABC/CL_X} becomes {@code %2fabc%2fcl_x}. */
	public static String encodeName(String name) {
		return URLEncoder.encode(name.toLowerCase(Locale.ROOT), StandardCharsets.UTF_8).replace("%2F", "%2f");
	}

	private static final String PROGRAM_INCLUDES = "/sap/bc/adt/programs/includes/";

	/** Strips fragments ({@code #start=…}) and source suffixes to get the object URI. */
	public static String objectUri(String uri) {
		String u = uri;
		int hash = u.indexOf('#');
		if (hash >= 0) {
			u = u.substring(0, hash);
		}
		for (String suffix : new String[] { "/source/main", "/includes/" }) {
			// a program include is an object of its own, not the include of a class or group
			int from = suffix.equals("/includes/") && u.startsWith(PROGRAM_INCLUDES) ? PROGRAM_INCLUDES.length() : 0;
			int i = u.indexOf(suffix, from);
			if (i >= 0) {
				u = u.substring(0, i);
			}
		}
		return u;
	}

	/** URI of the source text of this object, optionally a class include. */
	public static String sourceUri(String objectUri, String include) {
		if (include == null || include.isBlank() || include.equalsIgnoreCase("main")) {
			return objectUri + "/source/main";
		}
		String inc = include.trim().toLowerCase(Locale.ROOT);
		if (!CLASS_INCLUDES.contains(inc)) {
			// the include comes from the model and becomes part of the URL path
			throw new IllegalArgumentException("Unknown class include '" + include + "'; use one of main, "
					+ String.join(", ", CLASS_INCLUDES) + ".");
		}
		return objectUri + "/includes/" + inc;
	}

	/** Class includes ADT offers besides the main source. */
	static final java.util.List<String> CLASS_INCLUDES = java.util.List.of("definitions", "implementations", "macros",
			"testclasses");
}
