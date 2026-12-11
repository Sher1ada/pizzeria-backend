package com

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction

// 1. DTOs Serializables
@Serializable
data class LoginRequest(
    val username: String,
    val password: String
)

@Serializable
data class CompleteOrderRequest(
    val sellerName: String = ""
)

@Serializable
data class LoginResponse(
    val success: Boolean,
    val message: String,
    val role: String? = null,
    val nombre: String? = null
)

@Serializable
data class Product(
    val id: String,
    val name: String,
    val description: String,
    val price: Double,
    val category: String,
    val stock: Int = 0
)

@Serializable
data class ProductRequest(
    val name: String,
    val description: String = "",
    val price: Double,
    val category: String = "Pizzas",
    val stock: Int = 0
)

@Serializable
data class UserDTO(
    val username: String,
    val role: String
)

@Serializable
data class CreateUserRequest(
    val username: String,
    val password: String,
    val role: String
)

@Serializable
data class OrderItemRequest(
    val productId: Int,
    val quantity: Int
)

@Serializable
data class CreateOrderRequest(
    val sellerUsername: String,
    val items: List<OrderItemRequest>
)

@Serializable
data class OrderDTO(
    val id: Int,
    val productName: String,
    val quantity: Int,
    val total: Double,
    val sellerUsername: String,
    val status: String
)

@Serializable
data class ApiResponse(
    val success: Boolean,
    val message: String
)

@Serializable
data class AiChatRequest(
    val username: String,
    val message: String
)

@Serializable
data class AiChatResponse(
    val reply: String,
    val orderCreated: Boolean = false
)

@Serializable
data class AiParsedOrder(
    val reply: String,
    val createOrder: Boolean = false,
    val items: List<OrderItemRequest> = emptyList()
)

val jsonSerializer = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val aiHttpClient = HttpClient(CIO)

private fun isPreparedPizza(name: String, category: String, stock: Int): Boolean {
    return category.equals("Pizzas", ignoreCase = true) ||
            name.lowercase().contains("pizza") ||
            stock >= 900
}

// Envía JSON en streaming (chunked) sin cabecera Content-Length para evitar mismatch en WasmJs + Render
suspend inline fun <reified T> ApplicationCall.respondJsonSafe(
    status: HttpStatusCode,
    data: T
) {
    val jsonText = jsonSerializer.encodeToString(data)
    this.respondTextWriter(contentType = ContentType.Application.Json, status = status) {
        write(jsonText)
    }
}

private fun ApplicationCall.hasRole(vararg allowedRoles: String): Boolean {
    val role = request.headers["X-User-Role"]?.uppercase()?.trim() ?: return false
    return allowedRoles.any { it.uppercase() == role }
}

// Función compartida para procesar pedidos (desde Caja, Web Cliente o Asistente IA)
private fun processAndSaveOrder(
    originTag: String,
    items: List<OrderItemRequest>,
    initialStatus: String
): String? {
    return transaction {
        for (item in items) {
            if (item.quantity <= 0) return@transaction "Cantidad inválida"

            val prodRow = ProductsTable.selectAll().where { ProductsTable.id eq item.productId }.singleOrNull()
                ?: return@transaction "Producto con ID ${item.productId} no existe"

            val prodName = prodRow[ProductsTable.name]
            val prodCategory = prodRow[ProductsTable.category]
            val currentStock = prodRow[ProductsTable.stock]
            val unitPrice = prodRow[ProductsTable.price]

            if (!isPreparedPizza(prodName, prodCategory, currentStock)) {
                if (currentStock < item.quantity) {
                    return@transaction "Stock insuficiente para $prodName (disponible:$currentStock)"
                }
                ProductsTable.update({ ProductsTable.id eq item.productId }) {
                    it[stock] = currentStock - item.quantity
                }
            }

            OrdersTable.insert {
                it[productName] = prodName
                it[quantity] = item.quantity
                it[total] = unitPrice * item.quantity
                it[sellerUsername] = originTag
                it[status] = initialStatus
            }
        }
        null
    }
}

// 2. Configuración de rutas
fun Application.configureRouting() {
    routing {
        get("/") {
            call.respondText("Servidor Ktor de Pizzería activo y conectado a Neon PostgreSQL.")
        }

        // --- AUTENTICACIÓN ---
        post("/login") {
            val request = try {
                call.receive<LoginRequest>()
            } catch (e: Exception) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, LoginResponse(false, "Formato de petición inválido"))
                return@post
            }

            val cleanUser = request.username.trim()
            val cleanPass = request.password.trim()

            if (cleanUser.isEmpty() || cleanPass.isEmpty()) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, LoginResponse(false, "Debes ingresar usuario y contraseña"))
                return@post
            }

            val user = transaction {
                UsersTable.selectAll().where {
                    (UsersTable.username eq cleanUser) and (UsersTable.password eq cleanPass)
                }.singleOrNull()
            }

            if (user != null) {
                call.respondJsonSafe(
                    HttpStatusCode.OK,
                    LoginResponse(
                        success = true,
                        message = "Bienvenido, ${user[UsersTable.username]}",
                        role = user[UsersTable.role],
                        nombre = user[UsersTable.username]
                    )
                )
            } else {
                call.respondJsonSafe(
                    HttpStatusCode.Unauthorized,
                    LoginResponse(success = false, message = "Usuario o contraseña incorrectos")
                )
            }
        }

        // --- REGISTRO PÚBLICO ---
        post("/register") {
            val req = try {
                call.receive<LoginRequest>()
            } catch (e: Exception) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "Datos inválidos"))
                return@post
            }

            val cleanUser = req.username.trim()
            val cleanPass = req.password.trim()

            if (cleanUser.length < 3 || cleanPass.length < 4) {
                call.respondJsonSafe(
                    HttpStatusCode.BadRequest,
                    ApiResponse(false, "El usuario debe tener al menos 3 caracteres y la contraseña 4.")
                )
                return@post
            }

            val exists = transaction {
                UsersTable.selectAll().where { UsersTable.username eq cleanUser }.count() > 0
            }

            if (exists) {
                call.respondJsonSafe(HttpStatusCode.Conflict, ApiResponse(false, "Ese nombre de usuario ya está registrado."))
                return@post
            }

            transaction {
                UsersTable.insert {
                    it[username] = cleanUser
                    it[password] = cleanPass
                    it[role] = "CLIENTE"
                }
            }

            call.respondJsonSafe(HttpStatusCode.Created, ApiResponse(true, "¡Cuenta creada! Ya puedes iniciar sesión."))
        }

        // --- RESTABLECER CONTRASEÑA ---
        post("/reset-password") {
            val req = try {
                call.receive<LoginRequest>()
            } catch (e: Exception) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "Datos inválidos"))
                return@post
            }

            val cleanUser = req.username.trim()
            val newPass = req.password.trim()

            if (cleanUser.isEmpty() || newPass.length < 4) {
                call.respondJsonSafe(
                    HttpStatusCode.BadRequest,
                    ApiResponse(false, "Ingresa tu usuario y una nueva contraseña de mínimo 4 caracteres.")
                )
                return@post
            }

            val updated = transaction {
                UsersTable.update({ UsersTable.username eq cleanUser }) {
                    it[password] = newPass
                }
            }

            if (updated > 0) {
                call.respondJsonSafe(HttpStatusCode.OK, ApiResponse(true, "Contraseña actualizada correctamente."))
            } else {
                call.respondJsonSafe(HttpStatusCode.NotFound, ApiResponse(false, "No existe ningún usuario con ese nombre."))
            }
        }

        // --- PRODUCTOS ---
        get("/products") {
            val products = transaction {
                ProductsTable.selectAll().orderBy(ProductsTable.id to SortOrder.ASC).map {
                    Product(
                        id = it[ProductsTable.id].toString(),
                        name = it[ProductsTable.name],
                        description = it[ProductsTable.description],
                        price = it[ProductsTable.price],
                        category = it[ProductsTable.category],
                        stock = it[ProductsTable.stock]
                    )
                }
            }
            call.respondJsonSafe(HttpStatusCode.OK, products)
        }

        post("/products") {
            if (!call.hasRole("ADMIN", "SUPERVISOR")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Permiso denegado: requiere rol ADMIN o SUPERVISOR"))
                return@post
            }

            val req = call.receive<ProductRequest>()
            if (req.name.isBlank() || req.price <= 0.0 || req.stock < 0) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "Nombre válido, precio > 0 y stock >= 0 son obligatorios"))
                return@post
            }

            transaction {
                ProductsTable.insert {
                    it[name] = req.name.trim()
                    it[description] = req.description.trim()
                    it[price] = req.price
                    it[category] = req.category.trim().ifEmpty { "Pizzas" }
                    it[stock] = req.stock
                }
            }
            call.respondJsonSafe(HttpStatusCode.Created, ApiResponse(true, "Producto agregado correctamente"))
        }

        put("/products/{id}") {
            if (!call.hasRole("ADMIN", "SUPERVISOR")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Permiso denegado"))
                return@put
            }

            val id = call.parameters["id"]?.toIntOrNull()
            if (id == null) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "ID inválido"))
                return@put
            }

            val req = call.receive<ProductRequest>()
            if (req.name.isBlank() || req.price <= 0.0 || req.stock < 0) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "Datos de producto inválidos"))
                return@put
            }

            val updated = transaction {
                ProductsTable.update({ ProductsTable.id eq id }) {
                    it[name] = req.name.trim()
                    it[description] = req.description.trim()
                    it[price] = req.price
                    it[category] = req.category.trim()
                    it[stock] = req.stock
                }
            }

            if (updated > 0) {
                call.respondJsonSafe(HttpStatusCode.OK, ApiResponse(true, "Producto actualizado"))
            } else {
                call.respondJsonSafe(HttpStatusCode.NotFound, ApiResponse(false, "Producto no encontrado"))
            }
        }

        delete("/products/{id}") {
            if (!call.hasRole("ADMIN")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Solo el ADMIN puede eliminar productos"))
                return@delete
            }

            val id = call.parameters["id"]?.toIntOrNull()
            if (id == null) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "ID inválido"))
                return@delete
            }

            val deleted = transaction {
                ProductsTable.deleteWhere { ProductsTable.id eq id }
            }

            if (deleted > 0) {
                call.respondJsonSafe(HttpStatusCode.OK, ApiResponse(true, "Producto eliminado"))
            } else {
                call.respondJsonSafe(HttpStatusCode.NotFound, ApiResponse(false, "Producto no encontrado"))
            }
        }

        // --- VENTAS / PEDIDOS ---
        get("/orders") {
            val orders = transaction {
                OrdersTable.selectAll().orderBy(OrdersTable.id to SortOrder.DESC).map {
                    OrderDTO(
                        id = it[OrdersTable.id],
                        productName = it[OrdersTable.productName],
                        quantity = it[OrdersTable.quantity],
                        total = it[OrdersTable.total],
                        sellerUsername = it[OrdersTable.sellerUsername],
                        status = it[OrdersTable.status]
                    )
                }
            }
            call.respondJsonSafe(HttpStatusCode.OK, orders)
        }

        // Registrar pedido (Si viene de WEB- o IA- queda PENDIENTE para el Vendedor; si viene de caja queda COMPLETADA)
        post("/orders") {
            val req = call.receive<CreateOrderRequest>()
            if (req.items.isEmpty() || req.sellerUsername.isBlank()) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "El carrito está vacío o falta el usuario"))
                return@post
            }

            val origin = req.sellerUsername.trim()
            val initialStatus = if (origin.startsWith("WEB-") || origin.startsWith("IA-")) "PENDIENTE" else "COMPLETADA"

            val error = processAndSaveOrder(origin, req.items, initialStatus)

            if (error == null) {
                val msg = if (initialStatus == "PENDIENTE") {
                    "¡Pedido enviado al vendedor para su preparación y cobro!"
                } else {
                    "Venta registrada correctamente"
                }
                call.respondJsonSafe(HttpStatusCode.Created, ApiResponse(true, msg))
            } else {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, error))
            }
        }

        // Marcar pedido pendiente como cobrado/despachado por el Vendedor (soporta PUT y POST)
        suspend fun handleCompleteOrder(call: ApplicationCall) {
            val id = call.parameters["id"]?.toIntOrNull()
            if (id == null) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "ID de pedido inválido"))
                return
            }

            val bodyReq = try {
                call.receive<CompleteOrderRequest>()
            } catch (e: Exception) {
                CompleteOrderRequest()
            }

            val sellerName = bodyReq.sellerName.trim()
                .ifEmpty { call.request.headers["X-Seller-Name"]?.trim() ?: "" }

            val updated = transaction {
                val existing = OrdersTable.selectAll().where { OrdersTable.id eq id }.singleOrNull()
                if (existing != null) {
                    val clientOrigin = existing[OrdersTable.sellerUsername]
                    val newOrigin = if (sellerName.isNotEmpty()) "$clientOrigin ->$sellerName" else clientOrigin
                    OrdersTable.update({ OrdersTable.id eq id }) {
                        it[status] = "COMPLETADA"
                        it[sellerUsername] = newOrigin
                    }
                } else 0
            }

            if (updated > 0) {
                call.respondJsonSafe(HttpStatusCode.OK, ApiResponse(true, "Pedido cobrado y despachado"))
            } else {
                call.respondJsonSafe(HttpStatusCode.NotFound, ApiResponse(false, "Pedido no encontrado"))
            }
        }

        put("/orders/{id}/complete") { handleCompleteOrder(call) }
        post("/orders/{id}/complete") { handleCompleteOrder(call) }

        // --- ASISTENTE DE IA PARA TOMA DE PEDIDOS ---
        post("/ai/chat") {
            val req = try {
                call.receive<AiChatRequest>()
            } catch (e: Exception) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, AiChatResponse("No pude leer tu mensaje."))
                return@post
            }

            val catalog = transaction {
                ProductsTable.selectAll().map {
                    val name = it[ProductsTable.name]
                    val category = it[ProductsTable.category]
                    val stock = it[ProductsTable.stock]
                    val disponibilidad = if (isPreparedPizza(name, category, stock)) {
                        "Preparada al momento (sin límite de stock)"
                    } else {
                        "Disponibles=$stock"
                    }
                    "ID=${it[ProductsTable.id]} - Nombre=$name - Desc=${it[ProductsTable.description]} - Precio=$${it[ProductsTable.price]} -$disponibilidad"
                }
            }

            if (catalog.isEmpty()) {
                call.respondJsonSafe(HttpStatusCode.OK, AiChatResponse("Por el momento no hay productos registrados en el menú."))
                return@post
            }

            val apiKey = System.getenv("GEMINI_API_KEY")?.trim()
            if (apiKey.isNullOrEmpty()) {
                call.respondJsonSafe(
                    HttpStatusCode.OK,
                    AiChatResponse("El asistente de IA aún no tiene configurada la variable GEMINI_API_KEY en el servidor.")
                )
                return@post
            }

            val systemPrompt = """
                Eres el Asistente Virtual de 'Pizzería Multiplataforma'. Tu objetivo es tomar el pedido del cliente de forma amable, rápida y precisa, y pasarlo directo a la caja de los vendedores.
                
                MENÚ ACTUAL DISPONIBLE EN BASE DE DATOS:
                ${catalog.joinToString("\n")}
                
                REGLAS ESTRICTAS:
                1. Responde ÚNICAMENTE con un objeto JSON válido (sin bloques markdown ```json) con esta estructura exacta:
                   {"reply": "tu respuesta amable al cliente", "createOrder": true/false, "items": [{"productId": 1, "quantity": 2}]}
                2. Las pizzas se preparan al momento y SIEMPRE están disponibles: NUNCA menciones stock numérico ni límites de stock para las pizzas. Solo menciona la cantidad disponible en bebidas o refrescos.
                3. Si el cliente saluda, pregunta qué hay en el menú o pregunta precios, pon "createOrder": false e "items": [] y muéstrale los productos y precios disponibles (indicando "(Preparada al momento)" en pizzas y "(Disponibles: X)" en refrescos).
                4. Si el cliente indica claramente qué producto(s) y cantidad(es) quiere ordenar (ej. "quiero 2 pizzas pepperoni y un refresco", "dame una hawaiana"):
                   - Para pizzas, no hay límite de cantidad.
                   - Para bebidas o refrescos, verifica que haya stock suficiente; si pide más cantidad de la disponible, pon "createOrder": false y dile cuántas unidades quedan.
                   - Si todo está disponible, pon "createOrder": true, llena "items" con los productId y quantity exactos, calcula el total en tu texto y dile que su orden ya fue enviada al vendedor.
            """.trimIndent()

            try {
                val payload = buildJsonObject {
                    putJsonArray("contents") {
                        addJsonObject {
                            putJsonArray("parts") {
                                addJsonObject {
                                    put("text", "$systemPrompt\n\nMensaje del cliente (${req.username}): ${req.message}")
                                }
                            }
                        }
                    }
                    putJsonObject("generationConfig") {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.2)
                    }
                }

                val geminiRes = aiHttpClient.post {
                    url {
                        protocol = URLProtocol.HTTPS
                        host = "generativelanguage.googleapis.com"
                        path("v1beta", "models", "gemini-3.5-flash-lite:generateContent")
                    }
                    header("x-goog-api-key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(payload.toString())
                }

                val rawBody = geminiRes.bodyAsText()
                val rootJson = jsonSerializer.parseToJsonElement(rawBody).jsonObject

                val apiError = rootJson["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
                if (!apiError.isNullOrBlank()) {
                    call.respondJsonSafe(
                        HttpStatusCode.OK,
                        AiChatResponse("Error de Gemini API (${geminiRes.status.value}): $apiError")
                    )
                    return@post
                }

                val textPart = rootJson["candidates"]
                    ?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("content")
                    ?.jsonObject?.get("parts")
                    ?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("text")
                    ?.jsonPrimitive?.content
                    ?.removePrefix("```json")
                    ?.removeSuffix("```")
                    ?.trim()

                if (textPart.isNullOrBlank()) {
                    call.respondJsonSafe(
                        HttpStatusCode.OK,
                        AiChatResponse("Respuesta inesperada de Gemini (${geminiRes.status.value}): ${rawBody.take(250)}")
                    )
                    return@post
                }

                val parsed = jsonSerializer.decodeFromString<AiParsedOrder>(textPart)

                if (parsed.createOrder && parsed.items.isNotEmpty()) {
                    val orderErr = processAndSaveOrder("IA-${req.username.trim()}", parsed.items, "PENDIENTE")
                    if (orderErr == null) {
                        call.respondJsonSafe(HttpStatusCode.OK, AiChatResponse(parsed.reply, orderCreated = true))
                    } else {
                        call.respondJsonSafe(
                            HttpStatusCode.OK,
                            AiChatResponse("No se pudo registrar el pedido: $orderErr", orderCreated = false)
                        )
                    }
                } else {
                    call.respondJsonSafe(HttpStatusCode.OK, AiChatResponse(parsed.reply, orderCreated = false))
                }
            } catch (e: Exception) {
                e.printStackTrace()
                call.respondJsonSafe(
                    HttpStatusCode.OK,
                    AiChatResponse("Ocurrió un inconveniente al consultar el asistente: ${e.message}")
                )
            }
        }

        // --- GESTIÓN DE USUARIOS ---
        get("/users") {
            if (!call.hasRole("ADMIN")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Acceso restringido a ADMIN"))
                return@get
            }

            val users = transaction {
                UsersTable.selectAll().map {
                    UserDTO(username = it[UsersTable.username], role = it[UsersTable.role])
                }
            }
            call.respondJsonSafe(HttpStatusCode.OK, users)
        }

        post("/users") {
            if (!call.hasRole("ADMIN")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Solo ADMIN puede crear usuarios"))
                return@post
            }

            val req = call.receive<CreateUserRequest>()
            val validRoles = listOf("ADMIN", "SUPERVISOR", "VENDEDOR", "CLIENTE")
            val roleUpper = req.role.uppercase().trim()

            if (req.username.isBlank() || req.password.length < 4 || roleUpper !in validRoles) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "Usuario válido, contraseña (mín. 4 caracteres) y rol válido son obligatorios"))
                return@post
            }

            val exists = transaction {
                UsersTable.selectAll().where { UsersTable.username eq req.username.trim() }.count() > 0
            }
            if (exists) {
                call.respondJsonSafe(HttpStatusCode.Conflict, ApiResponse(false, "El usuario ya existe"))
                return@post
            }

            transaction {
                UsersTable.insert {
                    it[username] = req.username.trim()
                    it[password] = req.password.trim()
                    it[role] = roleUpper
                }
            }
            call.respondJsonSafe(HttpStatusCode.Created, ApiResponse(true, "Usuario creado correctamente"))
        }

        delete("/users/{username}") {
            if (!call.hasRole("ADMIN")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Solo ADMIN puede eliminar usuarios"))
                return@delete
            }

            val targetUser = call.parameters["username"]?.trim() ?: ""
            if (targetUser == "admin" || targetUser.isEmpty()) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "No se puede eliminar al administrador principal"))
                return@delete
            }

            val deleted = transaction {
                UsersTable.deleteWhere { UsersTable.username eq targetUser }
            }
            if (deleted > 0) {
                call.respondJsonSafe(HttpStatusCode.OK, ApiResponse(true, "Usuario eliminado"))
            } else {
                call.respondJsonSafe(HttpStatusCode.NotFound, ApiResponse(false, "Usuario no encontrado"))
            }
        }
    }
}