package com.nzt.edt.extdumper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class ExternalObjectXml {
    private static final String MD = "http://v8.1c.ru/8.3/MDClasses";
    private static final String XR = "http://v8.1c.ru/8.3/xcf/readable";
    private static final Set<String> COMMON_PROPERTIES = Set.of(
        "Name", "Synonym", "Comment", "DefaultForm", "AuxiliaryForm");
    private static final Set<String> REPORT_PROPERTIES = Set.of(
        "MainDataCompositionSchema", "DefaultSettingsForm", "AuxiliarySettingsForm",
        "DefaultVariantForm", "VariantsStorage", "SettingsStorage");
    private static final Set<String> EXTERNAL_CHILDREN = Set.of(
        "Attribute", "TabularSection", "Form", "Template");

    private ExternalObjectXml() {}

    static void convert(Path root, String name, boolean report) throws Exception {
        String kind = report ? "Report" : "DataProcessor";
        var parser = DocumentBuilderFactory.newInstance();
        parser.setNamespaceAware(true);
        parser.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var builder = parser.newDocumentBuilder();
        var transformer = TransformerFactory.newInstance().newTransformer();
        var document = builder.parse(root.toFile());
        Element object = requiredChild(document.getDocumentElement(), MD, kind);
        object = (Element) document.renameNode(object, MD, "External" + kind);
        Element info = requiredChild(object, MD, "InternalInfo");
        Element contained = child(info, XR, "ContainedObject");
        if (contained == null) {
            contained = document.createElementNS(XR, "xr:ContainedObject");
            var externalClass = document.createElementNS(XR, "xr:ClassId");
            var objectId = document.createElementNS(XR, "xr:ObjectId");
            objectId.setTextContent(UUID.randomUUID().toString());
            contained.appendChild(externalClass);
            contained.appendChild(objectId);
            info.insertBefore(contained, info.getFirstChild());
        }
        Element classId = requiredChild(contained, XR, "ClassId");
        classId.setTextContent(report ? "e41aff26-25cf-4bb6-b6c1-3f478a75f374"
            : "c3831ec8-d8d5-4f93-8a22-f9bfae07327f");

        // Reusing a built-in type ID makes Configurator resolve form attributes to the built-in type.
        Map<String, String> identities = new HashMap<>();
        addExternalIdentity(identities, object.getAttribute("uuid"));
        addExternalIdentity(identities, requiredChild(contained, XR, "ObjectId").getTextContent());
        for (Node node = info.getFirstChild(); node != null;) {
            Node next = node.getNextSibling();
            if (node instanceof Element type && XR.equals(type.getNamespaceURI())
                    && "GeneratedType".equals(type.getLocalName())) {
                if ("Manager".equals(type.getAttribute("category"))) {
                    info.removeChild(node);
                } else {
                    addExternalIdentity(identities, requiredChild(type, XR, "TypeId").getTextContent());
                    addExternalIdentity(identities, requiredChild(type, XR, "ValueId").getTextContent());
                }
            }
            node = next;
        }

        Element properties = requiredChild(object, MD, "Properties");
        Set<String> allowed = new HashSet<>(COMMON_PROPERTIES);
        if (report) {
            allowed.addAll(REPORT_PROPERTIES);
        }
        retainChildren(properties, allowed);
        Element children = child(object, MD, "ChildObjects");
        if (children != null) {
            retainChildren(children, EXTERNAL_CHILDREN);
        }

        Pattern reference = Pattern.compile("(?<![\\p{L}\\p{N}_])" + kind
            + "(Object|TabularSection|TabularSectionRow)?\\." + Pattern.quote(name)
            + "(?![\\p{L}\\p{N}_])");
        rewriteReferences(document.getDocumentElement(), reference, identities);
        transformer.transform(new DOMSource(document), new StreamResult(root.toFile()));

        Path contents = root.resolveSibling(name);
        if (!Files.isDirectory(contents)) {
            return;
        }
        try (var files = Files.walk(contents)) {
            for (Path xml : files.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".xml")).toList()) {
                var child = builder.parse(xml.toFile());
                if (rewriteReferences(child.getDocumentElement(), reference, identities)) {
                    transformer.transform(new DOMSource(child), new StreamResult(xml.toFile()));
                }
            }
        }
    }

    private static Element requiredChild(Element parent, String namespace, String name) throws IOException {
        Element result = child(parent, namespace, name);
        if (result == null) {
            throw new IOException("В XML объекта отсутствует " + name);
        }
        return result;
    }

    private static Element child(Element parent, String namespace, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && namespace.equals(element.getNamespaceURI())
                    && name.equals(element.getLocalName())) {
                return element;
            }
        }
        return null;
    }

    private static void retainChildren(Element parent, Set<String> allowed) {
        for (Node node = parent.getFirstChild(); node != null;) {
            Node next = node.getNextSibling();
            if (node instanceof Element element && !allowed.contains(element.getLocalName())) {
                parent.removeChild(node);
            }
            node = next;
        }
    }

    private static void addExternalIdentity(Map<String, String> identities, String id) {
        if (!id.isEmpty()) {
            String externalKey = "EDT ExtDumper external object:" + id;
            identities.put(id, UUID.nameUUIDFromBytes(externalKey.getBytes(StandardCharsets.UTF_8)).toString());
        }
    }

    private static boolean rewriteReferences(Node node, Pattern reference, Map<String, String> identities) {
        boolean changed = false;
        if (node instanceof Element element) {
            var attributes = element.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                changed |= rewriteReferences(attributes.item(i), reference, identities);
            }
            for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
                changed |= rewriteReferences(child, reference, identities);
            }
        } else if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.ATTRIBUTE_NODE) {
            String original = node.getNodeValue();
            String updated = identities.getOrDefault(original, reference.matcher(original).replaceAll("External$0"));
            if (!original.equals(updated)) {
                node.setNodeValue(updated);
                changed = true;
            }
        }
        return changed;
    }
}
