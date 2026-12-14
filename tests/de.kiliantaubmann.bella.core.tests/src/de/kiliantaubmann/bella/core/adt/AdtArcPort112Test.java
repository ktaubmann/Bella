package de.kiliantaubmann.bella.core.adt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * Fixes ported from ARC-1 1.12: includes checked and activated in their main
 * program, readable trace analyses, deleted TADIR entries, the APLO schema,
 * unconfirmed saves and the Page Preferred load unit.
 */
class AdtArcPort112Test {

	private static final String INCLUDE = "/sap/bc/adt/programs/includes/zinc";
	private static final String NS = "xmlns:include=\"http://www.sap.com/adt/programs/includes\" "
			+ "xmlns:adtcore=\"http://www.sap.com/adt/core\"";

	/** Include metadata as SAP_BASIS 7.58 sends it (7.50 and 8.16 alike, per ARC-1); attributes trimmed. */
	static String include(int count, String... mains) {
		StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><include:abapInclude "
				+ "include:contextRefCount=\"" + count + "\" adtcore:type=\"PROG/I\" adtcore:name=\"ZINC\" " + NS + ">");
		for (String m : mains) {
			sb.append("<include:contextRef adtcore:uri=\"").append(m).append("\" adtcore:type=\"PROG/P\" "
					+ "adtcore:name=\"ZMAIN\"/>");
		}
		return sb.append("</include:abapInclude>").toString();
	}

	private static FakeAdt system() {
		FakeAdt adt = new FakeAdt();
		adt.systems.add(new AdtSystem("dev", "S4H_100", "S4H", "100", "DEVELOPER", true, "EN"));
		return adt;
	}

	@Test
	void includeIsCheckedInItsOnlyMainProgram() throws Exception {
		List<String> bodies = new ArrayList<>();
		FakeAdt adt = system().route("GET " + INCLUDE, r -> FakeAdt.ok(include(1, "/sap/bc/adt/programs/programs/zmain")))
				.route("POST /sap/bc/adt/checkruns", r -> {
					bodies.add(r.body());
					return FakeAdt.ok("<chkrun:checkRunReports xmlns:chkrun=\"http://www.sap.com/adt/checkrun\"/>");
				});
		AdtClient c = new AdtClient(adt.stateless("dev"));
		assertTrue(c.syntaxCheck(INCLUDE, "WRITE 1.", CancelToken.NONE).isEmpty());
		// the check object carries the main program, the unsaved source stays the include's own
		assertTrue(bodies.get(0).contains("adtcore:uri=\"" + INCLUDE
				+ "?context=%2Fsap%2Fbc%2Fadt%2Fprograms%2Fprograms%2Fzmain\""), bodies.get(0));
		assertTrue(bodies.get(0).contains("chkrun:uri=\"" + INCLUDE + "/source/main\""), bodies.get(0));

		c.syntaxCheck(List.of(INCLUDE, "/sap/bc/adt/oo/classes/zcl_a"), u -> false, CancelToken.NONE);
		assertTrue(bodies.get(1).contains(INCLUDE + "?context="), bodies.get(1));
		assertTrue(bodies.get(1).contains("adtcore:uri=\"/sap/bc/adt/oo/classes/zcl_a\""), bodies.get(1));
	}

	@Test
	void includeWithSeveralMainProgramsIsNotChecked() throws Exception {
		FakeAdt adt = system().route("GET " + INCLUDE, r -> FakeAdt.ok(include(3)));
		List<AdtClient.Message> msgs = new AdtClient(adt.stateless("dev")).syntaxCheck(INCLUDE, null, false,
				CancelToken.NONE);
		assertEquals(1, msgs.size());
		assertEquals("Warning", msgs.get(0).severity());
		assertTrue(msgs.get(0).text().contains("ZINC belongs to 3 main programs"), msgs.get(0).text());
		assertFalse(adt.log.stream().anyMatch(l -> l.contains("checkruns")), adt.log.toString());
	}

	@Test
	void includeContextOnlyFromOneMainProgramWithAPlainPath() {
		assertEquals("/sap/bc/adt/programs/programs/zmain",
				AdtClient.parseIncludeContext(include(1, "/sap/bc/adt/programs/programs/zmain")).main());
		assertEquals("/sap/bc/adt/programs/programs/%2fns%2fmain",
				AdtClient.parseIncludeContext(include(1, "/sap/bc/adt/programs/programs/%2fns%2fmain")).main());
		// 8.16 counts a main program it never generated without naming it
		assertNull(AdtClient.parseIncludeContext(include(1)).main());
		assertNull(AdtClient.parseIncludeContext(include(1, "/sap/bc/adt/programs/programs/x?y=1")).main());
		assertNull(AdtClient.parseIncludeContext(include(1, "/sap/bc/adt/../x")).main());
		assertNull(AdtClient.parseIncludeContext("REPORT zinc.").main());
	}

	@Test
	void includeIsActivatedInItsMainProgram() throws Exception {
		List<String> bodies = new ArrayList<>();
		FakeAdt adt = system().route("GET " + INCLUDE, r -> FakeAdt.ok(include(1, "/sap/bc/adt/programs/programs/zmain")))
				.route("POST /sap/bc/adt/activation", r -> {
					bodies.add(r.body());
					return FakeAdt.ok("");
				});
		List<AdtClient.Message> msgs = new AdtClient(adt.stateless("dev")).activate(List.of(
				new AdtObjectRef(INCLUDE, "ZINC", "PROG/I", "", ""),
				new AdtObjectRef("/sap/bc/adt/programs/programs/zmain", "ZMAIN", "PROG/P", "", "")), CancelToken.NONE);
		assertTrue(msgs.isEmpty(), msgs.toString());
		assertTrue(bodies.get(0).contains("adtcore:uri=\"" + INCLUDE
				+ "?context=%2Fsap%2Fbc%2Fadt%2Fprograms%2Fprograms%2Fzmain\" adtcore:name=\"ZINC\""), bodies.get(0));
		assertTrue(bodies.get(0).contains("adtcore:uri=\"/sap/bc/adt/programs/programs/zmain\" adtcore:name=\"ZMAIN\""),
				bodies.get(0));
		// the main program itself is no include: no metadata read for it
		assertFalse(adt.log.contains("GET /sap/bc/adt/programs/programs/zmain"), adt.log.toString());
	}

	/** Shapes of ARC-1's fixtures recorded on 7.58 and 7.50, names neutral. */
	private static final String HITLIST = "<?xml version=\"1.0\" encoding=\"utf-8\"?><trc:hitlist "
			+ "xmlns:trc=\"http://www.sap.com/adt/runtime/traces/abaptraces\" xmlns:adtcore=\"http://www.sap.com/adt/core\">"
			+ "<atom:link rel=\"parent\" href=\"/sap/bc/adt/runtime/traces/abaptraces/T1\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/>"
			+ "<trc:entry topDownIndex=\"1\" index=\"865\" hitCount=\"1\" recursionDepth=\"0\" description=\"Call M.  "
			+ "ZCL_DEMO-&gt;SLOW\"><trc:callingProgram adtcore:context=\"ZCL_DEMO=============CP\" byteCodeOffset=\"135\" "
			+ "adtcore:uri=\"/sap/bc/adt/oo/classes/zcl_demo/source/main#start=21\" adtcore:type=\"CLAS/OC\" "
			+ "adtcore:name=\"ZCL_DEMO\"/><trc:calledProgram adtcore:context=\"ZCL_DEMO=============CP\"/>"
			+ "<trc:grossTime time=\"336903\" percentage=\"83.233\"/><trc:traceEventNetTime time=\"336903\" "
			+ "percentage=\"83.233\"/><trc:proceduralNetTime time=\"336903\" percentage=\"83.233\"/></trc:entry>"
			+ "<trc:entry topDownIndex=\"2\" index=\"633\" hitCount=\"1\" recursionDepth=\"0\" description=\"DB: Open  "
			+ "SEOMETAREL\"><trc:callingProgram adtcore:context=\"SAPLSEOR\" byteCodeOffset=\"2438\"/><trc:calledProgram "
			+ "adtcore:context=\"\"/><trc:grossTime time=\"31457\" percentage=\"7.7716\"/><trc:traceEventNetTime "
			+ "time=\"31457\" percentage=\"7.7716\"/></trc:entry></trc:hitlist>";

	private static final String DB_ACCESSES = "<?xml version=\"1.0\" encoding=\"utf-8\"?><trc:dbAccesses "
			+ "totalDbTime=\"8387\" xmlns:trc=\"http://www.sap.com/adt/runtime/traces/abaptraces\" "
			+ "xmlns:adtcore=\"http://www.sap.com/adt/core\"><trc:dbAccess index=\"4\" tableName=\"TADIR\" "
			+ "statement=\"select\" type=\"OpenSQL\" totalCount=\"1\" bufferedCount=\"0\"><trc:accessTime total=\"4668\" "
			+ "applicationServer=\"0\" database=\"4668\" ratioOfTraceTotal=\"1.4\"/><trc:callingProgram "
			+ "adtcore:context=\"ZCL_DEMO=============CP\" adtcore:uri=\"/sap/bc/adt/oo/classes/zcl_demo/source/main#start=57\" "
			+ "adtcore:name=\"ZCL_DEMO\"/></trc:dbAccess></trc:dbAccesses>";

	private static final String AGGREGATED = "<?xml version=\"1.0\" encoding=\"utf-8\"?><exc:exception "
			+ "xmlns:exc=\"http://www.sap.com/abapxml/types/communicationframework\"><namespace id=\"com.sap.adt\"/>"
			+ "<type id=\"ExceptionInvalidData\"/><message lang=\"EN\">Data is invalid and could not be converted</message>"
			+ "<properties><entry key=\"com.sap.adt.communicationFramework.subType\">invalidRequestForAggregatedTraces"
			+ "</entry></properties></exc:exception>";

	private static ToolResult diagnose(FakeAdt adt, String json) {
		return new AdtToolProvider(adt, () -> "dev").call("adt_diagnose", Json.parseObject(json), CancelToken.NONE);
	}

	@Test
	void traceAnalysesAreReadFromSapsShape() {
		String base = "GET " + AdtDiagnostics.TRACES + "/T1/";
		FakeAdt adt = system().route(base + "hitlist", r -> FakeAdt.ok(HITLIST))
				.route(base + "dbAccesses", r -> FakeAdt.ok(DB_ACCESSES))
				.route(base + "statements", r -> new AdtResponse(400, "application/xml", AGGREGATED));
		ToolResult hits = diagnose(adt, "{\"action\":\"traces\",\"id\":\"T1\"}");
		assertFalse(hits.isError(), hits.content());
		assertTrue(hits.content().contains("- 1 | 336903 (83.233%) | 336903 (83.233%) | Call M. ZCL_DEMO->SLOW | "
				+ "ZCL_DEMO=============CP | ZCL_DEMO line 21\n"), hits.content());
		assertTrue(hits.content().contains("- 1 | 31457 (7.7716%) | 31457 (7.7716%) | DB: Open SEOMETAREL |  | SAPLSEOR\n"),
				hits.content());

		ToolResult one = diagnose(adt, "{\"action\":\"traces\",\"id\":\"T1\",\"max_results\":1}");
		assertTrue(one.content().contains("… 1 more of 2 not shown"), one.content());

		ToolResult db = diagnose(adt, "{\"action\":\"traces\",\"id\":\"T1\",\"part\":\"db_accesses\"}");
		assertTrue(db.content().contains("database time in total 8387 µs"), db.content());
		assertTrue(db.content().contains("- TADIR | select | OpenSQL | 1, 0 | 4668 (4668, 0) 1.4% | ZCL_DEMO line 57"),
				db.content());

		ToolResult statements = diagnose(adt, "{\"action\":\"traces\",\"id\":\"T1\",\"part\":\"statements\"}");
		assertFalse(statements.isError(), statements.content());
		assertTrue(statements.content().contains("This trace is aggregated"), statements.content());
	}

	@Test
	void deletedTadirEntryIsNoGhost() {
		FakeAdt adt = system()
				.route("GET /sap/bc/adt/repository/informationsystem/search",
						r -> FakeAdt.ok("<adtcore:objectReferences xmlns:adtcore=\"http://www.sap.com/adt/core\"/>"))
				.route("POST /sap/bc/adt/datapreview/freestyle", r -> {
					Map<String, List<String>> cols = new LinkedHashMap<>();
					cols.put("PGMID", List.of("R3TR"));
					cols.put("OBJECT", List.of("CLAS"));
					cols.put("OBJ_NAME", List.of("ZCL_GONE"));
					cols.put("DEVCLASS", List.of("ZPKG"));
					cols.put("AUTHOR", List.of("DEVELOPER"));
					cols.put("SRCSYSTEM", List.of("S4H"));
					cols.put("DELFLAG", List.of("X"));
					return FakeAdt.ok(AdtStoredTextTest.table(cols));
				});
		ToolResult r = new AdtToolProvider(adt, () -> "dev").call("adt_search_objects",
				Json.parseObject("{\"query\":\"zcl_gone\",\"search_in\":\"tadir\"}"), CancelToken.NONE);
		assertTrue(r.content().contains("TADIR: R3TR CLAS package ZPKG, author DEVELOPER, source system S4H, deleted\n"),
				r.content());
		assertTrue(r.content().contains("Deleted: TADIR keeps the entry"), r.content());
		assertFalse(r.content().contains("Only in TADIR"), r.content());
	}

	@Test
	void applicationLogObjectsAreCheckedAgainstSapsSchema() {
		assertTrue(AdtServerDriven.ofUri("/sap/bc/adt/applicationlog/objects/zlog").schemaCheck());
	}

	@Test
	void acceptedButUnconfirmedSaveIsReported() {
		String uri = "/sap/bc/adt/applicationlog/objects/zlog";
		FakeAdt adt = system().route("POST " + uri + "?_action=LOCK", r -> FakeAdt.ok(
				"<DATA><LOCK_HANDLE>H</LOCK_HANDLE><CORRNR></CORRNR><IS_LOCAL>X</IS_LOCAL></DATA>"))
				.route("POST " + uri + "?_action=UNLOCK", r -> FakeAdt.ok(""))
				.route("PUT " + uri + "/source/main", r -> new AdtResponse(202, "text/plain", ""));
		AdtException e = org.junit.jupiter.api.Assertions.assertThrows(AdtException.class,
				() -> AdtClient.writeSourceAs(adt.stateful("dev"), uri, "{}", "application/json", null, CancelToken.NONE));
		assertTrue(e.getMessage().contains("did not confirm"), e.getMessage());
		assertTrue(adt.log.contains("S POST " + uri + "?_action=UNLOCK&lockHandle=H"), adt.log.toString());
	}

	@Test
	void pagePreferredLoadUnitOnlyOnActiveColumnStoreTables() throws Exception {
		String row = AdtTableSettingsTest.settings("active");
		String column = row.replace("<ts:storageType/>", "<ts:storageType>C</ts:storageType>");
		String patched = AdtTableSettings.patched(column, Json.parseObject("{\"load_unit\":\"p\"}"));
		assertEquals(column.replace("<ts:loadUnit/>", "<ts:loadUnit>P</ts:loadUnit>"), patched);
		assertEquals("P", AdtTableSettings.parse(patched).loadUnit());
		assertTrue(AdtTableSettings.describe(AdtTableSettings.parse(patched)).contains("\"load_unit\": \"P\""));
		// already P: the document stays as it is
		assertEquals(patched, AdtTableSettings.patched(patched, Json.parseObject("{\"load_unit\":\"P\"}")));
		for (String refused : List.of(row, AdtTableSettingsTest.settings("new").replace("<ts:storageType/>",
				"<ts:storageType>C</ts:storageType>"), column.replace("<ts:loadUnit/>", "<ts:loadUnit>C</ts:loadUnit>"))) {
			AdtException e = org.junit.jupiter.api.Assertions.assertThrows(AdtException.class,
					() -> AdtTableSettings.patched(refused, Json.parseObject("{\"load_unit\":\"P\"}")));
			assertTrue(e.getMessage().contains("activated column-store table"), e.getMessage());
		}
		AdtException other = org.junit.jupiter.api.Assertions.assertThrows(AdtException.class,
				() -> AdtTableSettings.patched(column, Json.parseObject("{\"load_unit\":\"C\"}")));
		assertTrue(other.getMessage().contains("only be set to P"), other.getMessage());
		assertTrue(AdtTableSettings.changes(Json.parseObject("{\"load_unit\":\"P\"}")));
	}
}
