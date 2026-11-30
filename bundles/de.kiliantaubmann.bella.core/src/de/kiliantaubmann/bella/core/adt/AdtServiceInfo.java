package de.kiliantaubmann.bella.core.adt;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import de.kiliantaubmann.bella.core.util.CancelToken;

/**
 * OData service information of a service binding: per service version its
 * definition, release state, publication state, URL and entity sets with
 * their navigations. Contract follows ARC-1 ({@code src/adt/service-info.ts},
 * MIT), whose fixtures come from SAP_BASIS 7.58.
 */
final class AdtServiceInfo {

	static final String BINDING_TYPE = "application/vnd.sap.adt.businessservices.servicebinding.v2+xml";

	/** SAP_BASIS 8.16 answers a plain application/xml Accept header for the V2 service list with HTTP 406. */
	static final String ODATA_V2_TYPES = "application/vnd.sap.adt.businessservices.odatav2.v3+xml, "
			+ "application/xml;q=0.8";

	private AdtServiceInfo() {
	}

	/** The binding first, then the service information of each version it declares. */
	static String read(AdtClient c, String name, CancelToken cancel) throws IOException {
		String binding = AdtDiagnostics.get(c,
				"/sap/bc/adt/businessservices/bindings/" + AdtObjectRef.encodeName(name.trim()), BINDING_TYPE, cancel);
		Document doc = AdtXml.parse(binding);
		List<Element> roots = AdtXml.elements(doc, "serviceBinding");
		if (roots.isEmpty()) {
			throw new AdtException(500, "SAP returned no service binding for " + name.trim().toUpperCase(Locale.ROOT) + ".");
		}
		Element root = roots.get(0);
		String bindingName = AdtXml.attr(root, "name").isEmpty() ? name.trim().toUpperCase(Locale.ROOT)
				: AdtXml.attr(root, "name");
		List<Element> details = AdtXml.elements(root, "binding");
		String type = details.isEmpty() ? "" : AdtXml.attr(details.get(0), "type");
		String version = details.isEmpty() ? "" : AdtXml.attr(details.get(0), "version");
		String category = details.isEmpty() ? "" : AdtXml.attr(details.get(0), "category");
		category = switch (category) {
		case "0" -> "UI";
		case "1" -> "Web API";
		default -> category;
		};
		StringBuilder sb = new StringBuilder("Service binding ").append(bindingName).append(": ").append(type)
				.append(version.isEmpty() ? "" : " " + version).append(category.isEmpty() ? "" : ", " + category)
				.append('\n');
		String collection = !type.equals("ODATA") ? null : switch (version) {
		case "V2" -> "/sap/bc/adt/businessservices/odatav2";
		case "V4" -> "/sap/bc/adt/businessservices/odatav4";
		default -> null;
		};
		List<Element> services = AdtXml.elements(root, "services");
		if (services.isEmpty()) {
			return sb.append("The binding declares no service.\n").toString();
		}
		for (Element service : services) {
			String serviceName = AdtXml.attr(service, "name");
			for (Element content : AdtXml.elements(service, "content")) {
				// only srvb:content; SAP_BASIS 8.16 nests an adtcore:content in its bindingTypeData
				if (content.getParentNode() != service) {
					continue;
				}
				String serviceVersion = AdtXml.attr(content, "version");
				List<Element> defs = AdtXml.elements(content, "serviceDefinition");
				String definition = defs.isEmpty() ? "" : AdtXml.attr(defs.get(0), "name");
				String release = AdtXml.attr(content, "releaseState");
				sb.append("\n").append(serviceName).append(" version ").append(serviceVersion)
						.append(definition.isEmpty() ? "" : ", service definition " + definition)
						.append(release.isEmpty() ? "" : ", release state " + release).append('\n');
				if (collection == null) {
					continue;
				}
				// the binding name in upper case: for a lower-case one SAP_BASIS 8.16 reports a
				// published service as not published, without URL and entity sets
				String path = collection + "/" + AdtClient.enc(bindingName.toUpperCase(Locale.ROOT)) + "?servicename="
						+ AdtClient.enc(serviceName) + "&serviceversion=" + AdtClient.enc(serviceVersion) + "&srvdname="
						+ AdtClient.enc(definition);
				String accept = version.equals("V2") ? ODATA_V2_TYPES : "application/xml";
				sb.append(version(AdtDiagnostics.get(c, path, accept, cancel), serviceName, serviceVersion));
			}
		}
		if (collection == null) {
			sb.append("\nService information (URL, entity sets) is available only for OData V2 and V4 bindings.\n");
		}
		return sb.toString();
	}

	/** One version from the V2 {@code serviceList} or the V4 {@code serviceGroup}. */
	static String version(String xml, String serviceName, String serviceVersion) throws IOException {
		Document doc = AdtXml.parse(xml);
		Element group = doc.getDocumentElement();
		Element service = null;
		for (Element e : AdtXml.elements(doc, "services")) {
			if (AdtXml.attr(e, "serviceId").equalsIgnoreCase(serviceName)
					&& AdtXml.attr(e, "serviceVersion").equals(serviceVersion)) {
				service = e;
				break;
			}
		}
		if (service == null) {
			// a missing entry must not look like a service without entity sets
			throw new AdtException(500, "SAP returned no service information for " + serviceName + " version "
					+ serviceVersion + ".");
		}
		// V2 reports the publication state per service, V4 on the group
		String published = AdtXml.attr(service, "published");
		if (published.isEmpty()) {
			published = AdtXml.attr(group, "published");
		}
		String url = AdtXml.attr(service, "serviceUrl");
		StringBuilder sb = new StringBuilder();
		sb.append("  published: ").append(switch (published) {
		case "true" -> "yes";
		case "false" -> "no";
		default -> "unknown";
		}).append('\n');
		if (!url.isEmpty()) {
			sb.append("  URL: ").append(url).append('\n');
		}
		if (!published.equals("true")) {
			return sb.append(published.equals("false")
					? "  SAP reports no entity sets for a service that is not published; publish it with adt_rap 'publish_srvb' to read them.\n"
					: "  SAP reported no recognized publication state; the entity sets are unknown.\n").toString();
		}
		List<Element> info = AdtXml.elements(service, "serviceInformation");
		if (info.isEmpty()) {
			return sb.append("  SAP returned no entity set information.\n").toString();
		}
		List<Element> sets = AdtXml.elements(info.get(0), "collection");
		sb.append("  entity sets:").append(sets.isEmpty() ? " none" : "").append('\n');
		for (Element set : sets) {
			sb.append("  - ").append(AdtXml.attr(set, "name"))
					.append("true".equals(AdtXml.attr(set, "isRoot")) ? " (root)" : "");
			List<Element> navs = AdtXml.elements(set, "navigation");
			for (int i = 0; i < navs.size(); i++) {
				sb.append(i == 0 ? ": " : ", ").append(AdtXml.attr(navs.get(i), "name")).append(" → ")
						.append(AdtXml.attr(navs.get(i), "target"));
			}
			sb.append('\n');
		}
		return sb.toString();
	}
}
