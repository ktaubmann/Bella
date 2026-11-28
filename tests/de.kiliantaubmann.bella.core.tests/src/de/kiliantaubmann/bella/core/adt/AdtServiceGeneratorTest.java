package de.kiliantaubmann.bella.core.adt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.tools.ChatMode;
import de.kiliantaubmann.bella.core.tools.ToolPolicy;
import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.tools.ToolSpec;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * SAP's RAP service generator over answers ARC-1 captured on SAP_BASIS 7.58
 * ({@code tests/fixtures/service-generators}, MIT; table renamed to ZTRAVEL).
 */
class AdtServiceGeneratorTest {

	private static final String FEED = "<?xml version=\"1.0\" encoding=\"utf-8\"?><atom:feed xmlns:atom=\"http://www.w3.org/2005/Atom\"><atom:entry><atom:category term=\"ABAP RESTful Application Programming Model\" label=\"Services of ABAP RESTful Application Programming Model (RAP).\"/><atom:content type=\"application/vnd.sap.adt.repository.generator.v1+json\" src=\"uiservice\"/><atom:id>uiservice</atom:id><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice/content?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel\" rel=\"http://www.sap.com/adt/repository/generator/content\" type=\"application/vnd.sap.adt.repository.generator.content.v1+json\"/><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice/schema?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel\" rel=\"http://www.sap.com/adt/repository/generator/schema\" type=\"application/vnd.sap.adt.repository.generator.schema.v1+json\"/><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice/uiconfig?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel\" rel=\"http://www.sap.com/adt/repository/generator/uiconfig\" type=\"application/vnd.sap.adt.repository.generator.uiconfig.v1+json\"/><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice/validation?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel&amp;checks=package%2creferencedobject%2cauthorization\" rel=\"http://www.sap.com/adt/repository/generator/validation\" type=\"application/vnd.sap.as+xml;charset=utf-8;dataname=com.sap.adt.StatusMessage\"/><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice/preview?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel\" rel=\"http://www.sap.com/adt/repository/generator/preview\" type=\"application/vnd.sap.adt.repository.generator.preview.v1+xml\"/><atom:link href=\"/sap/bc/adt/businessservices/generators/uiservice?referencedObject=%2fsap%2fbc%2fadt%2fddic%2ftables%2fztravel\" rel=\"http://www.sap.com/adt/repository/generator\" type=\"application/vnd.sap.adt.repository.generator.v1+json\"/><atom:title>OData UI Service</atom:title></atom:entry></atom:feed>";
	private static final String CONTENT = "{\n  \"metadata\": {},\n  \"general\": {\n    \"referenceObjectName\": \"ZTRAVEL\",\n    \"description\": \"ZTRAVEL\"\n  },\n  \"businessObject\": {\n    \"dataModelEntity\": {\n      \"cdsName\": \"ZR_ZTRAVEL\"\n    },\n    \"behavior\": {\n      \"implementationType\": \"Managed\",\n      \"implementationClass\": \"ZBP_ZTRAVEL\",\n      \"draftTable\": \"ZZTRAVEL_D\"\n    }\n  },\n  \"serviceProjection\": {\n    \"name\": \"ZC_ZTRAVEL\"\n  },\n  \"businessService\": {\n    \"serviceDefinition\": {\n      \"name\": \"ZUI_ZTRAVEL_O4\"\n    },\n    \"serviceBinding\": {\n      \"name\": \"ZUI_ZTRAVEL_O4\",\n      \"bindingType\": \"OData V4 - UI\"\n    }\n  }\n}\n";
	private static final String VALID = "<?xml version=\"1.0\" encoding=\"utf-8\"?><asx:abap version=\"1.0\" xmlns:asx=\"http://www.sap.com/abapxml\"><asx:values><DATA><SEVERITY>OK</SEVERITY><SHORT_TEXT/><LONG_TEXT/></DATA></asx:values></asx:abap>";
	private static final String INVALID = "<?xml version=\"1.0\" encoding=\"utf-8\"?><asx:abap version=\"1.0\" xmlns:asx=\"http://www.sap.com/abapxml\"><asx:values><DATA><SEVERITY>ERROR</SEVERITY><SHORT_TEXT>I_LANGUAGE of type DDLS already exists.</SHORT_TEXT><LONG_TEXT/></DATA></asx:values></asx:abap>";
	private static final String PREVIEW = "<?xml version=\"1.0\" encoding=\"utf-8\"?><adtcore:objectReferences xmlns:adtcore=\"http://www.sap.com/adt/core\"><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/ddic/ddl/sources/zr_ztravel\" adtcore:type=\"DDLS/DF\" adtcore:name=\"ZR_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/bo/behaviordefinitions/zr_ztravel\" adtcore:type=\"BDEF/BDO\" adtcore:name=\"ZR_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/oo/classes/zbp_ztravel\" adtcore:type=\"CLAS/OC\" adtcore:name=\"ZBP_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/ddic/tables/zztravel_d\" adtcore:type=\"TABL/DT\" adtcore:name=\"ZZTRAVEL_D\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/ddic/ddl/sources/zc_ztravel\" adtcore:type=\"DDLS/DF\" adtcore:name=\"ZC_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/bo/behaviordefinitions/zc_ztravel\" adtcore:type=\"BDEF/BDO\" adtcore:name=\"ZC_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/ddic/ddlx/sources/zc_ztravel\" adtcore:type=\"DDLX/EX\" adtcore:name=\"ZC_ZTRAVEL\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/ddic/srvd/sources/zui_ztravel_o4\" adtcore:type=\"SRVD/SRV\" adtcore:name=\"ZUI_ZTRAVEL_O4\" adtcore:description=\"CREATE\"/><adtcore:objectReference adtcore:uri=\"/sap/bc/adt/businessservices/bindings/zui_ztravel_o4\" adtcore:type=\"SRVB/SVB\" adtcore:name=\"ZUI_ZTRAVEL_O4\" adtcore:description=\"CREATE\"/></adtcore:objectReferences>";
	private static final String ROOT = "/sap/bc/adt/businessservices/generators/uiservice";

	/** A system answering like 7.58; planned objects exist after the run in {@code after}. */
	private static final class Sap {
		final List<AdtRequest> posts = new ArrayList<>();
		final Set<String> existing = new HashSet<>();
		String after = "$TMP";
		String validation = VALID;
		boolean ran;
		final FakeAdt adt = new FakeAdt();

		Sap() {
			adt.systems.add(new AdtSystem("dev", "S4H_100", "S4H", "100", "DEVELOPER", true, "EN"));
			adt.route("GET /sap/bc/adt/repository/generators", r -> FakeAdt.ok(FEED))
					.route("GET " + ROOT + "/content", r -> FakeAdt.ok(CONTENT))
					.route("POST " + ROOT + "/validation", r -> {
						posts.add(r);
						return FakeAdt.ok(validation);
					})
					.route("POST " + ROOT + "/preview", r -> {
						posts.add(r);
						return FakeAdt.ok(PREVIEW);
					})
					.route("POST " + ROOT + "?", r -> {
						posts.add(r);
						ran = true;
						return FakeAdt.ok("");
					})
					.route("GET /sap/bc/adt/ddic/tables/ztravel", r -> FakeAdt.ok("<blue:blueSource "
							+ "xmlns:blue=\"http://www.sap.com/wbobj/blue\" xmlns:adtcore=\"http://www.sap.com/adt/core\" "
							+ "adtcore:version=\"active\"/>"))
					.route("GET /sap/bc/adt/", r -> {
						String name = r.path().replaceFirst(".*/", "").toUpperCase(java.util.Locale.ROOT);
						boolean there = ran || existing.contains(name);
						return there ? FakeAdt.ok("<x xmlns:adtcore=\"http://www.sap.com/adt/core\"><adtcore:packageRef "
								+ "adtcore:name=\"" + (ran ? after : "ZOTHER") + "\"/></x>")
								: new AdtResponse(404, "text/plain", "not found");
					});
		}

		ToolResult call(String json) {
			return new AdtToolProvider(adt, () -> "dev").call("adt_rap", Json.parseObject(json), CancelToken.NONE);
		}
	}

	private static final String GENERATE = "{\"action\":\"generate_service\",\"generator\":\"ui\",\"name\":\"ztravel\","
			+ "\"package\":\"$TMP\"";

	@Test
	void dryRunChecksAndListsWithoutCreating() {
		Sap sap = new Sap();
		ToolResult r = sap.call(GENERATE + ",\"dry_run\":true}");
		assertFalse(r.isError(), r.content());
		assertTrue(r.content().startsWith("Generator uiservice for table ZTRAVEL, package $TMP\nDry run: SAP's validation "
				+ "passed; nothing was created. Planned objects:\n- DDLS/DF ZR_ZTRAVEL\n"), r.content());
		assertTrue(r.content().contains("- SRVB/SVB ZUI_ZTRAVEL_O4\n"), r.content());
		assertFalse(sap.ran);
		// metadata first, with package and language; SAP's key order kept
		String input = sap.posts.get(0).body();
		assertTrue(input.startsWith("{\"metadata\":{\"package\":\"$TMP\",\"masterLanguage\":\"EN\"},\"general\":"), input);
		assertTrue(sap.posts.get(0).path().endsWith("&checks=package%2Creferencedobject%2Cauthorization"),
				sap.posts.get(0).path());
		assertEquals("application/vnd.sap.adt.repository.generator.content.v1+json", sap.posts.get(0).contentType());
	}

	@Test
	void runCreatesOnceAndReadsBack() {
		Sap sap = new Sap();
		ToolResult r = sap.call(GENERATE + ",\"changes\":\"{\\\"businessService\\\":{\\\"serviceBinding\\\":"
				+ "{\\\"name\\\":\\\"ZUI_TRAVEL\\\"}}}\"}");
		assertFalse(r.isError(), r.content());
		assertTrue(r.content().contains("Generated (not published):\n- DDLS/DF ZR_ZTRAVEL: found\n"), r.content());
		assertTrue(r.content().contains("adt_rap 'publish_srvb' name ZUI_ZTRAVEL_O4"), r.content());
		List<AdtRequest> runs = sap.posts.stream().filter(p -> p.path().startsWith(ROOT + "?")).toList();
		assertEquals(1, runs.size());
		assertTrue(runs.get(0).body().contains("\"serviceBinding\":{\"name\":\"ZUI_TRAVEL\",\"bindingType\""),
				runs.get(0).body());

		Sap moved = new Sap();
		moved.after = "ZOTHER";
		ToolResult m = moved.call(GENERATE + "}");
		assertTrue(m.isError() && m.content().contains("not every object was confirmed")
				&& m.content().contains("ZR_ZTRAVEL: in another package"), m.content());
	}

	@Test
	void refusesBeforeRunning() {
		Sap invalid = new Sap();
		invalid.validation = INVALID;
		ToolResult v = invalid.call(GENERATE + "}");
		assertTrue(v.isError() && v.content().contains("- ERROR: I_LANGUAGE of type DDLS already exists."), v.content());
		assertFalse(invalid.ran);

		Sap existing = new Sap();
		existing.existing.add("ZC_ZTRAVEL");
		ToolResult e = existing.call(GENERATE + "}");
		assertTrue(e.isError() && e.content().contains("These objects exist already: DDLS/DF ZC_ZTRAVEL"), e.content());
		assertFalse(existing.ran);

		Sap sap = new Sap();
		for (String bad : List.of(",\"changes\":\"{\\\"metadata\\\":{}}\"", ",\"changes\":\"{\\\"nope\\\":1}\"",
				",\"changes\":\"{\\\"general\\\":{\\\"referenceObjectName\\\":\\\"ZOTHER\\\"}}\"",
				",\"changes\":\"[1]\"", ",\"transport\":\"S4HK900001\"")) {
			ToolResult b = sap.call(GENERATE + bad + "}");
			assertTrue(b.isError(), bad + ": " + b.content());
		}
		assertTrue(sap.call("{\"action\":\"generate_service\",\"generator\":\"x\",\"name\":\"ZTRAVEL\"}").isError());
		assertFalse(sap.ran);
		assertTrue(sap.posts.stream().noneMatch(p -> p.path().startsWith(ROOT + "?")));
	}

	@Test
	void packageGuardAndPolicy() {
		Sap sap = new Sap();
		AdtToolProvider p = new AdtToolProvider(sap.adt, () -> "dev", () -> "ZSALES");
		JsonObject in = Json.parseObject("{\"action\":\"generate_service\",\"generator\":\"ui\",\"name\":\"ZTRAVEL\","
				+ "\"package\":\"ZFOREIGN\"}");
		assertTrue(p.refuse("adt_rap", in, CancelToken.NONE).orElse("").contains("package ZFOREIGN"));
		assertTrue(p.refuse("adt_rap", Json.parseObject("{\"action\":\"generate_service\",\"name\":\"ZTRAVEL\","
				+ "\"package\":\"ZSALES\"}"), CancelToken.NONE).isEmpty());
		ToolSpec rap = p.listTools().stream().filter(t -> t.name().equals("adt_rap")).findFirst().orElseThrow();
		assertEquals(ToolPolicy.Decision.CONFIRM, new ToolPolicy(List.of(), ChatMode.NORMAL).decide(rap,
				Json.parseObject("{\"action\":\"generate_service\"}")));
	}
}
