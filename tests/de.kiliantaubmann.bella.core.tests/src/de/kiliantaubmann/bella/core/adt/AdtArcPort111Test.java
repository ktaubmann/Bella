package de.kiliantaubmann.bella.core.adt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * Ports from ARC-1 1.10 and 1.11: DDIC check after a failed table
 * activation, service binding information, customizing requests and the
 * severity filter of application logs.
 */
class AdtArcPort111Test {

	private static FakeAdt system() {
		FakeAdt adt = new FakeAdt();
		adt.systems.add(new AdtSystem("dev", "S4H_100", "S4H", "100", "DEVELOPER", true, "EN"));
		return adt;
	}

	private static ToolResult call(FakeAdt adt, String tool, String json) {
		return new AdtToolProvider(adt, () -> "dev").call(tool, Json.parseObject(json), CancelToken.NONE);
	}

	@Test
	void failedStructureActivationNamesTheField() {
		List<String> checks = new ArrayList<>();
		FakeAdt adt = system()
				.route("POST /sap/bc/adt/activation", r -> FakeAdt.ok("<chkl:messages xmlns:chkl=\"http://www.sap.com/abapxml/checklist\">"
						+ "<msg type=\"E\" href=\"/sap/bc/adt/ddic/structures/zs_order\"><shortText><txt>Nametab for table "
						+ "ZS_ORDER cannot be generated</txt></shortText></msg></chkl:messages>"))
				.route("POST /sap/bc/adt/checkruns", r -> {
					checks.add(r.body());
					return FakeAdt.ok("<chkrun:checkRunReports xmlns:chkrun=\"http://www.sap.com/adt/checkrun\"><chkrun:checkMessageList>"
							+ "<chkrun:checkMessage chkrun:uri=\"/sap/bc/adt/ddic/structures/zs_order/source/main#start=4,11\" "
							+ "chkrun:type=\"E\" chkrun:shortText=\"Type ZDOES_NOT_EXIST is unknown\"/>"
							+ "<chkrun:checkMessage chkrun:uri=\"/sap/bc/adt/ddic/structures/zs_order/source/main#start=4,11\" "
							+ "chkrun:type=\"E\" chkrun:shortText=\"Type ZDOES_NOT_EXIST is unknown\"/>"
							+ "<chkrun:checkMessage chkrun:uri=\"/sap/bc/adt/ddic/structures/zs_order/source/main\" "
							+ "chkrun:type=\"E\" chkrun:shortText=\"Nametab for table  ZS_ORDER cannot be generated\"/>"
							+ "<chkrun:checkMessage chkrun:uri=\"/sap/bc/adt/ddic/structures/zs_order/source/main#start=2\" "
							+ "chkrun:type=\"W\" chkrun:shortText=\"Enhancement category missing\"/>"
							+ "</chkrun:checkMessageList></chkrun:checkRunReports>");
				});
		ToolResult r = call(adt, "adt_activate", "{\"objects\":[{\"name\":\"ZS_ORDER\",\"type\":\"TABL/DS\"}]}");
		assertTrue(r.isError(), r.content());
		assertTrue(r.content().endsWith("DDIC check of the inactive ZS_ORDER:\n- [line 4, column 11] Type ZDOES_NOT_EXIST "
				+ "is unknown\n"), r.content());
		assertEquals(1, checks.size());
		assertTrue(checks.get(0).contains("adtcore:uri=\"/sap/bc/adt/ddic/structures/zs_order\" chkrun:version=\"inactive\""),
				checks.get(0));

		// a class gets no DDIC check; a check that cannot run is said so
		FakeAdt cls = system().route("POST /sap/bc/adt/activation", r2 -> FakeAdt.ok(
				"<chkl:messages xmlns:chkl=\"http://www.sap.com/abapxml/checklist\"><msg type=\"E\"><shortText><txt>Error"
						+ "</txt></shortText></msg></chkl:messages>"));
		ToolResult c = call(cls, "adt_activate", "{\"objects\":[{\"name\":\"ZCL_A\",\"type\":\"CLAS\"}]}");
		assertFalse(c.content().contains("DDIC check"), c.content());
		assertTrue(cls.log.stream().noneMatch(l -> l.contains("checkruns")), cls.log.toString());
		ToolResult t = call(cls, "adt_activate", "{\"objects\":[{\"name\":\"ZTAB\",\"type\":\"TABL/DT\"}]}");
		assertTrue(t.content().contains("the DDIC check of the inactive ZTAB could not run"), t.content());
	}

	private static String binding(String version, String category) {
		return "<srvb:serviceBinding srvb:published=\"true\" adtcore:name=\"ZUI_DEMO\" adtcore:type=\"SRVB/SVB\" "
				+ "xmlns:srvb=\"http://www.sap.com/adt/ddic/ServiceBindings\" xmlns:adtcore=\"http://www.sap.com/adt/core\">"
				+ "<srvb:services srvb:name=\"ZUI_DEMO\"><srvb:content srvb:version=\"0001\" srvb:releaseState=\"NOT_RELEASED\">"
				+ "<srvb:serviceDefinition adtcore:uri=\"/sap/bc/adt/ddic/srvd/sources/zui_def\" adtcore:type=\"SRVD/SRV\" "
				+ "adtcore:name=\"ZUI_DEF\"/>"
				// SAP_BASIS 8.16 nests an adtcore:content without a version
				+ "<srvb:bindingTypeData><adtcore:content adtcore:encoding=\"base64\"/></srvb:bindingTypeData>"
				+ "</srvb:content></srvb:services><srvb:binding srvb:type=\"ODATA\" srvb:version=\""
				+ version + "\" srvb:category=\"" + category + "\"><srvb:implementation adtcore:name=\"ZUI_DEMO\"/>"
				+ "</srvb:binding></srvb:serviceBinding>";
	}

	private static final String NS = "xmlns:serviceInfo=\"http://www.sap.com/categories/serviceinformation\"";

	@Test
	void serviceBindingInfo() {
		List<String> paths = new ArrayList<>();
		FakeAdt v4 = system()
				.route("GET /sap/bc/adt/businessservices/bindings/zui_demo", r -> {
					assertEquals(AdtServiceInfo.BINDING_TYPE, r.headers().get("Accept"));
					return FakeAdt.ok(binding("V4", "0"));
				})
				.route("GET /sap/bc/adt/businessservices/odatav4/ZUI_DEMO", r -> {
					paths.add(r.path());
					return FakeAdt.ok("<odatav4:serviceGroup odatav4:published=\"true\" adtcore:name=\"ZUI_DEMO\" "
							+ "xmlns:odatav4=\"http://www.sap.com/categories/odatav4\" xmlns:adtcore=\"http://www.sap.com/adt/core\">"
							+ "<odatav4:services odatav4:repositoryId=\"SRVD\" odatav4:serviceId=\"ZUI_DEMO\" "
							+ "odatav4:serviceVersion=\"0001\" odatav4:serviceUrl=\"/sap/opu/odata4/sap/zui_demo/srvd/sap/zui_demo/0001/\">"
							+ "<serviceInfo:serviceInformation serviceInfo:name=\"ZUI_DEMO\" " + NS + "><serviceInfo:collection "
							+ "serviceInfo:name=\"Orders\" serviceInfo:isRoot=\"true\"><serviceInfo:navigation serviceInfo:name=\"_Item\" "
							+ "serviceInfo:target=\"Items\"/></serviceInfo:collection><serviceInfo:collection serviceInfo:name=\"Items\" "
							+ "serviceInfo:isRoot=\"false\"/></serviceInfo:serviceInformation></odatav4:services></odatav4:serviceGroup>");
				});
		ToolResult r = call(v4, "adt_read_source", "{\"name\":\"ZUI_DEMO\",\"type\":\"SRVB\",\"include\":\"service_info\"}");
		assertEquals("Service binding ZUI_DEMO: ODATA V4, UI\n\nZUI_DEMO version 0001, service definition ZUI_DEF, release "
				+ "state NOT_RELEASED\n  published: yes\n  URL: /sap/opu/odata4/sap/zui_demo/srvd/sap/zui_demo/0001/\n"
				+ "  entity sets:\n  - Orders (root): _Item → Items\n  - Items\n", r.content());
		assertEquals(List.of("/sap/bc/adt/businessservices/odatav4/ZUI_DEMO?servicename=ZUI_DEMO&serviceversion=0001"
				+ "&srvdname=ZUI_DEF"), paths);

		FakeAdt v2 = system()
				.route("GET /sap/bc/adt/businessservices/bindings/zui_demo", r2 -> FakeAdt.ok(binding("V2", "1")))
				.route("GET /sap/bc/adt/businessservices/odatav2/ZUI_DEMO", r2 -> {
					// SAP_BASIS 8.16 answers 406 without the v3 media type
					assertEquals(AdtServiceInfo.ODATA_V2_TYPES, r2.headers().get("Accept"));
					return FakeAdt.ok("<odatav2:serviceList "
						+ "xmlns:odatav2=\"http://www.sap.com/categories/odatav2\"><odatav2:services odatav2:serviceId=\"ZUI_DEMO\" "
						+ "odatav2:serviceVersion=\"0001\" odatav2:serviceUrl=\"\" odatav2:published=\"false\">"
						+ "<serviceInfo:serviceInformation " + NS + "/></odatav2:services></odatav2:serviceList>");
				});
		String unpublished = call(v2, "adt_read_source",
				"{\"name\":\"ZUI_DEMO\",\"type\":\"SRVB\",\"include\":\"service_info\"}").content();
		assertTrue(unpublished.startsWith("Service binding ZUI_DEMO: ODATA V2, Web API\n"), unpublished);
		assertTrue(unpublished.contains("  published: no\n  SAP reports no entity sets for a service that is not published"),
				unpublished);

		// another version in the answer must not look like a service without entity sets
		FakeAdt other = system()
				.route("GET /sap/bc/adt/businessservices/bindings/zui_demo", r2 -> FakeAdt.ok(binding("V2", "0")))
				.route("GET /sap/bc/adt/businessservices/odatav2/ZUI_DEMO", r2 -> FakeAdt.ok("<odatav2:serviceList "
						+ "xmlns:odatav2=\"http://www.sap.com/categories/odatav2\"><odatav2:services odatav2:serviceId=\"ZUI_DEMO\" "
						+ "odatav2:serviceVersion=\"0002\" odatav2:published=\"true\"/></odatav2:serviceList>"));
		ToolResult missing = call(other, "adt_read_source",
				"{\"name\":\"ZUI_DEMO\",\"type\":\"SRVB\",\"include\":\"service_info\"}");
		assertTrue(missing.isError() && missing.content().contains("no service information for ZUI_DEMO version 0001"),
				missing.content());
	}

	private static final String TM = "xmlns:tm=\"http://www.sap.com/cts/adt/tm\"";

	@Test
	void customizingRequest() {
		List<String> bodies = new ArrayList<>();
		String[] type = { "W" };
		FakeAdt adt = system().route("POST /sap/bc/adt/cts/transportrequests", r -> {
			bodies.add(r.body());
			return FakeAdt.ok("<tm:root " + TM + "><tm:request tm:number=\"S4HK900300\" tm:type=\"" + type[0]
					+ "\" tm:target=\"\"><tm:task tm:number=\"S4HK900301\"/></tm:request></tm:root>");
		});
		assertEquals("Created customizing request S4HK900300 (local: no transport target) in S4H_100.", call(adt,
				"adt_transport_manage", "{\"action\":\"create\",\"request_type\":\"w\",\"description\":\"Pricing\"}")
				.content());
		assertTrue(bodies.get(0).contains("tm:useraction=\"newrequest\""), bodies.get(0));
		assertTrue(bodies.get(0).contains("tm:type=\"W\" tm:target=\"\""), bodies.get(0));

		type[0] = "K";
		ToolResult wrong = call(adt, "adt_transport_manage",
				"{\"action\":\"create\",\"request_type\":\"W\",\"description\":\"Pricing\",\"target\":\"qas\"}");
		assertTrue(wrong.isError() && wrong.content().contains("with type K instead of W"), wrong.content());
		assertTrue(bodies.get(1).contains("tm:target=\"QAS\""), bodies.get(1));

		ToolResult pkg = call(adt, "adt_transport_manage",
				"{\"action\":\"create\",\"request_type\":\"W\",\"description\":\"Pricing\",\"package\":\"ZSALES\"}");
		assertTrue(pkg.isError() && pkg.content().contains("workbench requests only"), pkg.content());
		assertTrue(call(adt, "adt_transport_manage", "{\"action\":\"create\",\"request_type\":\"T\",\"description\":\"x\"}")
				.isError());
		assertEquals(2, bodies.size());
	}

	@Test
	void applicationLogBySeverity() {
		String handle = "ABCDEFGHIJKLMNOPQRSTUV";
		List<String> paths = new ArrayList<>();
		String[] type = { "E" };
		FakeAdt adt = system().route("GET " + AdtAppLog.SERVICE, r -> {
			paths.add(r.path());
			if (r.path().contains("ApplicationLogMessageSet")) {
				return FakeAdt.ok("{\"d\":{\"results\":[{\"LogHandle\":\"" + handle + "\",\"MessageNumber\":\"000003\","
						+ "\"Type\":\"" + type[0] + "\",\"Text\":\"Posting failed\",\"Timestamp\":\"20260101120000\","
						+ "\"HasLongText\":false,\"HasDetailText\":false,\"DetailLevel\":\"2\",\"ContextField1\":\"1000\","
						+ "\"ContextField2\":\"4711\",\"ContextField3\":\"\",\"ContextField4\":\"\",\"ContextField5\":\"\"}]}}");
			}
			return FakeAdt.ok("{\"d\":{\"results\":[{\"LogNumber\":\"00000000000000000042\",\"LogHandle\":\"" + handle
					+ "\",\"Object\":\"ZSALES\",\"SubObject\":\"POST\",\"ExternalNumber\":\"\",\"Severity\":\"E\","
					+ "\"CreatedAt\":\"20260101120000\",\"MessageTotalCount\":17}]}}");
		});
		String log = "{\"action\":\"application_log\",\"log_number\":\"00000000000000000042\",\"severities\":\"a, e\"}";
		ToolResult r = call(adt, "adt_table_contents", log);
		assertEquals("Application log 00000000000000000042: object ZSALES / POST, severity E, created 20260101120000, "
				+ "17 messages in all; only types A, E are shown\n000003 E 20260101120000: Posting failed [level 2] [context "
				+ "1000 | 4711 |  |  | ]\nPages are read one by one; the log can change in between.", r.content());
		assertTrue(paths.get(1).contains("&$filter=Type%20eq%20%27A%27%20or%20Type%20eq%20%27E%27&"), paths.get(1));

		type[0] = "W";
		assertTrue(call(adt, "adt_table_contents", log).content().contains("answered unexpectedly"));
		int before = paths.size();
		for (String bad : List.of("X", "E,E", "E' or 1 eq 1")) {
			ToolResult b = call(adt, "adt_table_contents", "{\"action\":\"application_log\",\"log_number\":"
					+ "\"00000000000000000042\",\"severities\":" + new com.google.gson.JsonPrimitive(bad) + "}");
			assertTrue(b.isError() && b.content().contains("A, E, W, I, S"), bad + ": " + b.content());
		}
		assertEquals(before, paths.size());
	}

	@Test
	void replacesOneExactPieceOfSource() {
		List<String> saved = new ArrayList<>();
		String[] current = { "REPORT zrep.\r\nWRITE 'old'.\r\nWRITE 'b'.\r\n" };
		String[] underLock = { null };
		FakeAdt adt = system()
				.route("GET /sap/bc/adt/programs/programs/zrep/source/main", r -> new AdtResponse(200, "text/plain",
						underLock[0] != null && adt0Locked[0] ? underLock[0] : current[0]))
				.route("POST /sap/bc/adt/checkruns", r -> FakeAdt.ok("<chkrun:checkRunReports "
						+ "xmlns:chkrun=\"http://www.sap.com/adt/checkrun\"/>"))
				.route("POST /sap/bc/adt/programs/programs/zrep?_action=LOCK", r -> {
					adt0Locked[0] = true;
					return FakeAdt.ok("<DATA><LOCK_HANDLE>H</LOCK_HANDLE><CORRNR></CORRNR><IS_LOCAL>X</IS_LOCAL></DATA>");
				})
				.route("PUT /sap/bc/adt/programs/programs/zrep/source/main", r -> {
					saved.add(r.body());
					return FakeAdt.ok("");
				})
				.route("POST /sap/bc/adt/programs/programs/zrep?_action=UNLOCK", r -> {
					adt0Locked[0] = false;
					return FakeAdt.ok("");
				});
		ToolResult r = call(adt, "adt_write_source", "{\"name\":\"ZREP\",\"type\":\"PROG\",\"old_text\":"
				+ "\"WRITE 'old'.\\n\",\"new_text\":\"WRITE 'new'.\\n\"}");
		assertFalse(r.isError(), r.content());
		assertTrue(r.content().startsWith("Saved the replaced text in ZREP"), r.content());
		assertEquals(List.of("REPORT zrep.\r\nWRITE 'new'.\r\nWRITE 'b'.\r\n"), saved);

		ToolResult twice = call(adt, "adt_write_source",
				"{\"name\":\"ZREP\",\"type\":\"PROG\",\"old_text\":\"WRITE\",\"new_text\":\"x\"}");
		assertTrue(twice.isError() && twice.content().contains("occurs twice"), twice.content());
		ToolResult both = call(adt, "adt_write_source", "{\"name\":\"ZREP\",\"type\":\"PROG\",\"old_text\":\"a\","
				+ "\"source\":\"REPORT zrep.\"}");
		assertTrue(both.isError(), both.content());
		assertTrue(call(adt, "adt_write_source", "{\"name\":\"ZREP\",\"type\":\"PROG\"}").isError());

		// changed between the read and the lock: nothing is saved
		underLock[0] = "REPORT zrep.\r\nWRITE 'old'.\r\nWRITE 'c'.\r\n";
		ToolResult changed = call(adt, "adt_write_source", "{\"name\":\"ZREP\",\"type\":\"PROG\",\"old_text\":"
				+ "\"WRITE 'old'.\",\"new_text\":\"WRITE 'new'.\"}");
		assertTrue(changed.isError() && changed.content().contains("the source changed since it was read"),
				changed.content());
		assertEquals(1, saved.size());
		assertFalse(adt0Locked[0], "unlocked after the refusal");
	}

	private final boolean[] adt0Locked = { false };
}
