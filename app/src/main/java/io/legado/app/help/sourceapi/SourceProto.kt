package io.legado.app.help.sourceapi

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.WireFormat
import java.io.ByteArrayOutputStream

private data class ProtoField(val name: String, val id: Int, val type: String, val wire: Int, val repeated: Boolean)
private fun schema(value: Any?): List<ProtoField> {
    val numbers = HashSet<Int>()
    return value.fields().map { (name, desc) ->
        val spec = desc.fields()
        val id = spec["id"].integer(1L..536870911, "field number").toInt()
        require(id !in 19000..19999 && numbers.add(id)) { "Reserved or duplicate protobuf field number" }
        val type = spec["type"].string("field type")
        val wire = when (type) {
            "varint" -> 0; "fixed64" -> 1; "string", "bytes" -> 2; "fixed32" -> 5
            else -> throw IllegalArgumentException("Unknown protobuf type: $type")
        }
        ProtoField(name, id, type, wire, spec["repeated"] == true)
    }
}
private fun unsigned(value: Any?): ULong = when (value) {
    is CharSequence -> value.toString().toULong()
    else -> value.integer(0..9007199254740991L, "unsigned integer (use decimal strings above 2^53-1)").toULong()
}
internal fun protobufNamespace() = jsObject().apply {
    method("encode", 2) { args ->
        val fields = schema(args.arg(0))
        val values = args.arg(1).fields()
        val buffer = ByteArrayOutputStream()
        val out = CodedOutputStream.newInstance(buffer)
        for (f in fields) {
            val value = values[f.name] ?: continue
            val items = if (f.repeated) value as? List<*> ?: error("${f.name} must be an array") else listOf(value)
            require(items.size <= 65536) { "Too many protobuf values" }
            for (item in items) {
                when (f.type) {
                    "varint" -> out.writeUInt64(f.id, unsigned(item).toLong())
                    "fixed64" -> out.writeFixed64(f.id, unsigned(item).toLong())
                    "fixed32" -> out.writeFixed32(f.id, unsigned(item).also { require(it <= UInt.MAX_VALUE.toULong()) }.toInt())
                    "string" -> out.writeString(f.id, item.string(f.name).also { require(it.length <= MAX_BYTES) })
                    "bytes" -> out.writeByteArray(f.id, item.bytes())
                }
                require(out.totalBytesWritten <= MAX_BYTES) { "Protobuf message too large" }
            }
        }
        out.flush(); buffer.toByteArray().jsBytes()
    }
    method("decode", 2) { args ->
        val fields = schema(args.arg(0)).associateBy { it.id }
        val input = CodedInputStream.newInstance(args.arg(1).bytes())
        val result = jsObject()
        val lists = fields.values.filter { it.repeated }.associate { it.id to mutableListOf<Any?>() }
        var count = 0
        fun read(f: ProtoField) {
            require(++count <= 65536) { "Too many protobuf values" }
            val v: Any = when (f.type) {
                "varint" -> input.readUInt64().toULong().toString()
                "fixed64" -> input.readFixed64().toULong().toString()
                "fixed32" -> input.readFixed32().toUInt().toLong().toDouble()
                "string" -> input.readStringRequireUtf8()
                else -> input.readByteArray().jsBytes()
            }
            if (f.repeated) lists.getValue(f.id).add(v) else result.field(f.name, v)
        }
        while (!input.isAtEnd) {
            val tag = input.readTag()
            val f = fields[WireFormat.getTagFieldNumber(tag)]
            val wire = WireFormat.getTagWireType(tag)
            when {
                f == null -> require(input.skipField(tag)) { "Unexpected protobuf end group" }
                f.wire == wire -> read(f)
                f.repeated && f.wire != 2 && wire == 2 -> {
                    val limit = input.pushLimit(input.readRawVarint32())
                    while (input.bytesUntilLimit > 0) read(f)
                    input.popLimit(limit)
                }
                else -> throw IllegalArgumentException("Wrong wire type for ${f.name}")
            }
        }
        lists.forEach { (id, values) -> result.field(fields.getValue(id).name, jsArray(values)) }
        result
    }
}
