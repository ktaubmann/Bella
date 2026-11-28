package de.kiliantaubmann.bella.core.adt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.junit.jupiter.api.Test;

import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

/** Extensions over answers ARC-1 captured on SAP_BASIS 7.58 ({@code tests/fixtures/extensions}, MIT). */
class AdtExtensionsTest {

	private static final String MEAL_META = "<?xml version=\"1.0\" encoding=\"utf-8\"?><blue:blueSource abapsource:sourceUri=\"./dsh_meal/source/main\" abapsource:fixPointArithmetic=\"false\" abapsource:activeUnicodeCheck=\"false\" adtcore:responsible=\"SAP\" adtcore:masterLanguage=\"EN\" adtcore:masterSystem=\"SAP\" adtcore:abapLanguageVersion=\"standard\" adtcore:name=\"DSH_MEAL\" adtcore:type=\"TABL/DT\" adtcore:changedAt=\"2016-02-23T17:46:46Z\" adtcore:version=\"active\" adtcore:createdAt=\"2013-04-12T00:00:00Z\" adtcore:changedBy=\"SAP\" adtcore:createdBy=\"SAP\" adtcore:description=\"Meal Table for Dictionary Search Helps\" adtcore:language=\"EN\" xmlns:blue=\"http://www.sap.com/wbobj/blue\" xmlns:abapsource=\"http://www.sap.com/adt/abapsource\" xmlns:adtcore=\"http://www.sap.com/adt/core\"><atom:link href=\"./dsh_meal/source/main/versions\" rel=\"http://www.sap.com/adt/relations/versions\" title=\"Historic versions\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"/sap/bc/adt/repository/informationsystem/abaplanguageversions?uri=%2Fsap%2Fbc%2Fadt%2Fddic%2Ftables%2Fdsh_meal\" rel=\"http://www.sap.com/adt/relations/informationsystem/abaplanguageversions\" type=\"application/vnd.sap.adt.nameditems.v1+xml\" title=\"Allowed ABAP language versions\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"./dsh_meal/source/main\" rel=\"http://www.sap.com/adt/relations/source\" type=\"text/plain\" title=\"Source Content\" etag=\"20160223174646001text/plain2\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"./dsh_meal/source/main\" rel=\"http://www.sap.com/adt/relations/source\" type=\"text/html\" title=\"Source Content (HTML)\" etag=\"\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"/sap/bc/adt/vit/wb/object_type/tabldt/object_name/DSH_MEAL\" rel=\"self\" type=\"application/vnd.sap.sapgui\" title=\"Representation in SAP Gui\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"/sap/bc/adt/ddic/db/settings/dsh_meal\" rel=\"http://www.sap.com/adt/relations/technicalsettings\" type=\"application/vnd.sap.adt.table.settings.v2+xml\" title=\"Technical Settings\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"/sap/bc/adt/vit/docu/object_type/tb/object_name/dsh_meal?masterLanguage=E&amp;mode=edit\" rel=\"http://www.sap.com/adt/relations/documentation\" type=\"application/vnd.sap.sapgui\" title=\"Documentation\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"./dsh_meal/enhancement/elements\" rel=\"http://www.sap.com/adt/relations/enhancements\" type=\"application/vnd.sap.adt.elementinfo+xml\" title=\"Enhancements\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><atom:link href=\"/sap/bc/adt/vit/wb/object_type/tabldt/object_name/DSH_MEAL#view=INDX\" rel=\"http://www.sap.com/adt/relations/indexes\" type=\"application/vnd.sap.sapgui\" title=\"Index Overview\" xmlns:atom=\"http://www.w3.org/2005/Atom\"/><adtcore:packageRef adtcore:uri=\"/sap/bc/adt/packages/sdsh\" adtcore:type=\"DEVC/K\" adtcore:name=\"SDSH\" adtcore:description=\"ABAP Dictionary internal: Poss.entries (F4)\"/></blue:blueSource>";
	private static final String MEAL_ELEMENTS = "<?xml version=\"1.0\" encoding=\"utf-8\"?><abapsource:elementInfo adtcore:uri=\"/sap/bc/adt/ddic/tables/dsh_meal\" adtcore:type=\"TABL/DT\" adtcore:name=\"dsh_meal\" xmlns:abapsource=\"http://www.sap.com/adt/abapsource\" xmlns:adtcore=\"http://www.sap.com/adt/core\"><abapsource:properties/><abapsource:documentation abapsource:rel=\"shorttext\" abapsource:type=\"text/plain\">Meal Table for Dictionary Search Helps</abapsource:documentation><abapsource:elementInfo adtcore:uri=\"/sap/bc/adt/ddic/structures/dsh_s_meal_append/source/main\" adtcore:type=\"TABL/DS\" adtcore:name=\"dsh_s_meal_append\"><abapsource:properties/><abapsource:documentation abapsource:rel=\"shorttext\" abapsource:type=\"text/plain\">Dictionary Search Helps: Meal Append</abapsource:documentation></abapsource:elementInfo></abapsource:elementInfo>";
	private static final String BDEF_BASE = "managed implementation in class bp_demo_rap_extensible unique;\nstrict(2);\nwith draft;\nextensible\n{\n  with validations on save;\n  with determinations on save;\n  with determinations on modify;\n  with additional save;\n}\n\ndefine behavior for DEMO_RAP_EXTENSIBLE\npersistent table demo_dbtab_root\ndraft table demo_dbtab_draf1\nlock master\ntotal etag Timestamp\nauthorization master ( global )\nextensible\n{\n  create;\n  update;\n  delete;\n\n  draft action Edit;\n  draft action Activate optimized;\n  draft action Discard;\n  draft action Resume;\n  draft determine action Prepare extensible;\n\n  field(readonly:update) KeyField;\n\n  determination setID on save { create; }\n\n  determine action trigger_all extensible\n  {\n    determination ( always ) setID;\n  }\n\n  mapping for demo_dbtab_root corresponding extensible\n  {\n    KeyField = key_field;\n    DataField = data_field;\n    Timestamp = crea_date_time;\n  }\n\n\n}";
	private static final String BDEF_EXTENSION = "extension implementation in class bp_demo_rap_extend1 unique;\n\nextend behavior for DEMO_RAP_EXTENSIBLE {\n\n determination MyDet1 on save { create; update; }\n extend determine action trigger_all {determination MyDet1; }\n}";

	private static FakeAdt system() {
		FakeAdt adt = new FakeAdt();
		adt.systems.add(new AdtSystem("dev", "S4H_100", "S4H", "100", "DEVELOPER", true, "EN"));
		return adt;
	}

	private static ToolResult call(FakeAdt adt, String json) {
		return new AdtToolProvider(adt, () -> "dev").call("adt_navigate", Json.parseObject(json), CancelToken.NONE);
	}

	@Test
	void appendsFromTheAdvertisedRelation() {
		FakeAdt adt = system()
				.route("GET /sap/bc/adt/ddic/tables/dsh_meal/enhancement/elements", r -> {
					assertEquals(AdtExtensions.ELEMENTS, r.headers().get("Accept"));
					return FakeAdt.ok(MEAL_ELEMENTS);
				})
				.route("GET /sap/bc/adt/ddic/tables/dsh_meal?version=active", r -> FakeAdt.ok(MEAL_META));
		ToolResult r = call(adt, "{\"action\":\"extensions\",\"name\":\"DSH_MEAL\",\"type\":\"TABL/DT\"}");
		assertEquals("DSH_MEAL: 1 direct append (whether a switch makes them active is not checked; read one with "
				+ "adt_read_source type TABL):\n- DSH_S_MEAL_APPEND\n", r.content());

		// a relation that points elsewhere is not followed
		FakeAdt moved = system().route("GET /sap/bc/adt/ddic/tables/dsh_meal?version=active", r2 -> FakeAdt.ok(
				MEAL_META.replace("./dsh_meal/enhancement/elements", "/sap/bc/adt/oo/classes/zcl_x")));
		ToolResult m = call(moved, "{\"action\":\"extensions\",\"name\":\"DSH_MEAL\",\"type\":\"TABL/DT\"}");
		assertTrue(m.isError() && m.content().contains("points elsewhere"), m.content());
		assertTrue(moved.log.stream().noneMatch(l -> l.contains("classes")), moved.log.toString());

		FakeAdt none = system().route("GET /sap/bc/adt/ddic/tables/dsh_meal?version=active", r2 -> FakeAdt.ok(
				MEAL_META.replace("http://www.sap.com/adt/relations/enhancements", "x")));
		assertTrue(call(none, "{\"action\":\"extensions\",\"name\":\"DSH_MEAL\",\"type\":\"TABL/DT\"}").content()
				.contains("advertises no enhancement relation"));
	}

	@Test
	void behaviorExtensionsAreVerifiedInTheirSource() {
		String used = "<usageReferences:usageReferenceResult xmlns:usageReferences=\"http://www.sap.com/adt/ris/usageReferences\" "
				+ "xmlns:adtcore=\"http://www.sap.com/adt/core\"><usageReferences:referencedObjects>"
				+ ref("/sap/bc/adt/bo/behaviordefinitions/demo_rap_extend1", "BDEF/BDO", "DEMO_RAP_EXTEND1")
				+ ref("/sap/bc/adt/bo/behaviordefinitions/demo_rap_uses", "BDEF/BDO", "DEMO_RAP_USES")
				+ ref("/sap/bc/adt/oo/classes/cl_x", "CLAS/OC", "CL_X")
				+ "</usageReferences:referencedObjects></usageReferences:usageReferenceResult>";
		FakeAdt adt = system()
				.route("GET /sap/bc/adt/bo/behaviordefinitions/demo_rap_extensible/source/main?version=active",
						r -> new AdtResponse(200, "text/plain", BDEF_BASE))
				.route("GET /sap/bc/adt/bo/behaviordefinitions/demo_rap_extend1/source/main?version=active",
						r -> new AdtResponse(200, "text/plain", BDEF_EXTENSION))
				// mentions the entity only in a comment and a projection
				.route("GET /sap/bc/adt/bo/behaviordefinitions/demo_rap_uses/source/main?version=active",
						r -> new AdtResponse(200, "text/plain", "projection;\n// extend behavior for DEMO_RAP_EXTENSIBLE\n"
								+ "define behavior for DEMO_RAP_PROJ { use create; }"))
				.route("POST /sap/bc/adt/repository/informationsystem/usageReferences", r -> FakeAdt.ok(used));
		ToolResult r = call(adt, "{\"action\":\"extensions\",\"name\":\"DEMO_RAP_EXTENSIBLE\",\"type\":\"BDEF\"}");
		assertTrue(r.content().startsWith("DEMO_RAP_EXTENSIBLE: 1 behavior extension:\n- DEMO_RAP_EXTEND1 extends "
				+ "DEMO_RAP_EXTENSIBLE\n"), r.content());
		assertTrue(call(adt, "{\"action\":\"extensions\",\"name\":\"CL_X\",\"type\":\"CLAS\"}").isError());
	}

	private static String ref(String uri, String type, String name) {
		return "<usageReferences:referencedObject uri=\"" + uri + "\" isResult=\"true\" canHaveChildren=\"false\">"
				+ "<usageReferences:adtObject adtcore:name=\"" + name + "\" adtcore:type=\"" + type + "\"><adtcore:packageRef "
				+ "adtcore:name=\"SAPDEMO\"/></usageReferences:adtObject></usageReferences:referencedObject>";
	}

	@Test
	void statementsCountOnlyAtTheTop() {
		assertEquals(Set.of("DEMO_RAP_EXTENSIBLE"), AdtExtensions.entities(BDEF_BASE, "define"));
		assertEquals(Set.of("DEMO_RAP_EXTENSIBLE"), AdtExtensions.entities(BDEF_EXTENSION, "extend"));
		assertEquals(Set.of(), AdtExtensions.entities("/* extend behavior for A */ 'extend behavior for B'\n"
				+ "define behavior for C { extend behavior for D; }", "extend"));
	}
}
