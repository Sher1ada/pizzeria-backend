package com

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.response.*

fun Application.configureHttp() {
    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("X-User-Role")
        anyHost()
    }

    // Evita que el proxy Gzip de Render provoque Content-Length mismatch en clientes WasmJs
    intercept(ApplicationCallPipeline.Plugins) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-transform")
        proceed()
    }
}