package com

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer

fun main() {
    initDatabase()

    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(CIO, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

// Esta función se ejecuta si el FatJar arranca mediante EngineMain (application.yaml)
fun Application.module() {
    initDatabase()
    configureHttp()
    configureSerialization()
    configureRouting()
}