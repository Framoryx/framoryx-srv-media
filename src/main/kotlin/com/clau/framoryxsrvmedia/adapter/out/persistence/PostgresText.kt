package com.clau.framoryxsrvmedia.adapter.out.persistence

object PostgresText {
    fun validate(vararg values: String?) {
        values.filterNotNull().forEach { value ->
            require('\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)) {
                "O texto não pode ser representado como UTF-8 no PostgreSQL."
            }
        }
    }
}
