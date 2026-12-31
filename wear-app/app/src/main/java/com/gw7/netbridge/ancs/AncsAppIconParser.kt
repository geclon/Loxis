package com.gw7.netbridge.ancs

internal fun extractItunesArtworkUrl(json: String): String? {
    val root = try {
        LookupJsonReader(json).read() as? Map<*, *>
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    val result = (root["results"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: return null
    return (result["artworkUrl100"] as? String)?.takeIf { it.isNotBlank() }
        ?: (result["artworkUrl60"] as? String)?.takeIf { it.isNotBlank() }
}

// The lookup parser also runs in JVM tests, where Android's JSONObject is a stub.
private class LookupJsonReader(json: String) {
    private val tokens = TOKEN.matcher(json)
    private var offset = 0
    private var token = nextToken()

    private fun nextToken(): String? {
        if (offset == tokens.regionEnd()) return null
        tokens.region(offset, tokens.regionEnd())
        require(tokens.lookingAt())
        offset = tokens.end()
        return tokens.group(1)
    }

    fun read(): Any? {
        val result = readValue(0)
        require(token == null)
        return result
    }

    private fun take(expected: String): Boolean {
        if (token != expected) return false
        token = nextToken()
        return true
    }

    private fun readValue(depth: Int): Any? {
        require(depth < 32)
        if (take("{")) {
            val fields = mutableMapOf<String, Any?>()
            if (take("}")) return fields
            do {
                val key = readString()
                require(take(":"))
                fields[key] = readValue(depth + 1)
            } while (take(","))
            require(take("}"))
            return fields
        }
        if (take("[")) {
            val items = mutableListOf<Any?>()
            if (take("]")) return items
            do {
                items.add(readValue(depth + 1))
            } while (take(","))
            require(take("]"))
            return items
        }
        val value = requireNotNull(token)
        if (value.startsWith('"')) return readString()
        require(value.first().isDigit() || value.first() == '-' || value in LITERALS)
        token = nextToken()
        // Only strings, arrays and objects are relevant to artwork.
        return null
    }

    private fun readString(): String {
        val value = requireNotNull(token)
        require(value.startsWith('"'))
        token = nextToken()
        return ESCAPE.replace(value.substring(1, value.lastIndex)) { match ->
            when (val escaped = match.value[1]) {
                'u' -> match.value.substring(2).toInt(16).toChar().toString()
                'b' -> "\b"
                'f' -> "\u000C"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                else -> escaped.toString()
            }
        }
    }

    companion object {
        private val TOKEN = Regex(
            """[ \t\r\n]*(?:("(?:[^"\\\x00-\x1F]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|[{}\[\],:]|true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)|\z)"""
        ).toPattern()
        private val ESCAPE = Regex("""\\(?:u[0-9a-fA-F]{4}|.)""")
        private val LITERALS = setOf("true", "false", "null")
    }
}
