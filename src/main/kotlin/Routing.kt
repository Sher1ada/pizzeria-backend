package com

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

val jsonSerializer = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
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

// Helper para validar rol recibido en cabecera HTTP "X-User-Role"
private fun ApplicationCall.hasRole(vararg allowedRoles: String): Boolean {
    val role = request.headers["X-User-Role"]?.uppercase()?.trim() ?: return false
    return allowedRoles.any { it.uppercase() == role }
}

// 2. Configuración de rutas
fun Application.configureRouting() {
    routing {
        // Healthcheck para Render
        get("/") {
            call.respondText("Servidor Ktor de Pizzería activo y conectado a Neon PostgreSQL.")
        }

        // --- AUTENTICACIÓN ---
        post("/login") {
            val request = try {
                call.receive<LoginRequest>()
            } catch (e: Exception) {
                call.respondJsonSafe(
                    HttpStatusCode.BadRequest,
                    LoginResponse(false, "Formato de petición inválido")
                )
                return@post
            }

            val cleanUser = request.username.trim()
            val cleanPass = request.password.trim()

            if (cleanUser.isEmpty() || cleanPass.isEmpty()) {
                call.respondJsonSafe(
                    HttpStatusCode.BadRequest,
                    LoginResponse(false, "Debes ingresar usuario y contraseña")
                )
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
                    LoginResponse(
                        success = false,
                        message = "Usuario o contraseña incorrectos"
                    )
                )
            }
        }

        // --- REGISTRO PÚBLICO (Crea cuenta con rol CLIENTE) ---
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

        // --- PRODUCTOS (Catálogo e Inventario) ---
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

        // Crear producto (Solo ADMIN o SUPERVISOR)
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

        // Actualizar producto / stock (Solo ADMIN o SUPERVISOR)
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

        // Eliminar producto (Solo ADMIN)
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

        // Registrar venta y descontar inventario (VENDEDOR, SUPERVISOR, ADMIN o CLIENTE)
        post("/orders") {
            val req = call.receive<CreateOrderRequest>()
            if (req.items.isEmpty() || req.sellerUsername.isBlank()) {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, "El carrito está vacío o falta el usuario"))
                return@post
            }

            val result = transaction {
                for (item in req.items) {
                    if (item.quantity <= 0) return@transaction "Cantidad inválida"

                    val prodRow = ProductsTable.selectAll().where { ProductsTable.id eq item.productId }.singleOrNull()
                        ?: return@transaction "Producto con ID ${item.productId} no existe"

                    val currentStock = prodRow[ProductsTable.stock]
                    if (currentStock < item.quantity) {
                        return@transaction "Stock insuficiente para ${prodRow[ProductsTable.name]} (disponible: $currentStock)"
                    }

                    val unitPrice = prodRow[ProductsTable.price]
                    val prodName = prodRow[ProductsTable.name]

                    // Descuenta stock
                    ProductsTable.update({ ProductsTable.id eq item.productId }) {
                        it[stock] = currentStock - item.quantity
                    }

                    // Registra venta
                    OrdersTable.insert {
                        it[productName] = prodName
                        it[quantity] = item.quantity
                        it[total] = unitPrice * item.quantity
                        it[sellerUsername] = req.sellerUsername.trim()
                        it[status] = "COMPLETADA"
                    }
                }
                null
            }

            if (result == null) {
                call.respondJsonSafe(HttpStatusCode.Created, ApiResponse(true, "Venta registrada correctamente"))
            } else {
                call.respondJsonSafe(HttpStatusCode.BadRequest, ApiResponse(false, result))
            }
        }

        // --- GESTIÓN DE USUARIOS (Solo ADMIN) ---
        get("/users") {
            if (!call.hasRole("ADMIN")) {
                call.respondJsonSafe(HttpStatusCode.Forbidden, ApiResponse(false, "Acceso restringido a ADMIN"))
                return@get
            }

            val users = transaction {
                UsersTable.selectAll().map {
                    UserDTO(
                        username = it[UsersTable.username],
                        role = it[UsersTable.role]
                    )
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