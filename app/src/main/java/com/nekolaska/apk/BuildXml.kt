package com.nekolaska.apk

import com.reandroid.arsc.coder.XmlSanitizer
import java.io.File
import java.io.IOException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

internal fun readBuildXml(file: File): Document {
    val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
    // APKEditor writes UTF-8 XML without a DTD. Reject declarations in the same text the
    // parser will read; Android's DOM factory does not implement Xerces' DTD feature switches.
    if (text.contains("<!DOCTYPE")) throw IOException("DOCTYPE is unsupported in decoded ${file.name}")
    val builder = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> throw SAXException("External XML entities are not allowed") }
    }
    return try {
        builder.parse(InputSource(StringReader(text)))
    } catch (error: SAXException) {
        throw IOException("Invalid decoded XML: ${file.name}", error)
    }
}

internal fun writeBuildXml(document: Document, file: File) {
    val factory = TransformerFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    }
    factory.newTransformer().apply {
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }.transform(DOMSource(document), StreamResult(file))
}

internal fun replaceBuildString(file: File, name: String, value: String): Boolean {
    val document = readBuildXml(file)
    val root = document.documentElement
    if (root.tagName != "resources") throw IOException("Invalid values file: ${file.name}")

    val entries = root.childNodes
    for (index in 0 until entries.length) {
        val entry = entries.item(index) as? Element ?: continue
        if (entry.getAttribute("name") != name) continue
        if (entry.tagName != "string" && !(entry.tagName == "item" && entry.getAttribute("type") == "string")) continue
        entry.textContent = XmlSanitizer.escapeQuote(value)
        writeBuildXml(document, file)
        return true
    }
    return false
}
