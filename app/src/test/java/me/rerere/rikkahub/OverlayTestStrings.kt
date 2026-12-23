package me.rerere.rikkahub

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Resolve the plain overlay labels from the actual locale files without an Android runtime. */
internal fun overlayTestStrings(directory: String): (Int) -> String {
    val file = File("src/main/res/$directory/strings.xml")
    val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
    val labels = (0 until nodes.length).associate { index ->
        val item = nodes.item(index)
        item.attributes.getNamedItem("name").nodeValue to item.textContent
    }
    val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    return { id -> labels.getValue(names.getValue(id)) }
}
