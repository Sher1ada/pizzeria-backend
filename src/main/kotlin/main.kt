package com

import io.ktor.server.cio.*
import io.ktor.server.engine.*

fun main() {
    // 1. Conecta a Neon y crea las tablas antes de abrir el servidor
    initDatabase()

    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    embeddedServer(CIO, port = port, host = "0.0.0.0") {
        configureHttp()
        configureSerialization()
        configureRouting()
    }.start(wait = true)
}