package com

import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.net.URI

// 1. Tabla de Usuarios
object UsersTable : Table("users") {
    val username = varchar("username", 50)
    val password = varchar("password", 100)
    val role = varchar("role", 20) // ADMIN, SUPERVISOR, VENDEDOR

    override val primaryKey = PrimaryKey(username)
}

// 2. Tabla de Productos (Menu / Inventario)
object ProductsTable : Table("products") {
    val id = integer("id").autoIncrement()
    val name = varchar("name", 100)
    val description = varchar("description", 255).default("")
    val price = double("price")
    val stock = integer("stock").default(0)
    val category = varchar("category", 50).default("Pizzas")

    override val primaryKey = PrimaryKey(id)
}

// 3. Tabla de Ventas / Pedidos
object OrdersTable : Table("orders") {
    val id = integer("id").autoIncrement()
    val productName = varchar("product_name", 100)
    val quantity = integer("quantity")
    val total = double("total")
    val sellerUsername = varchar("seller_username", 50)
    val status = varchar("status", 30).default("COMPLETADA")

    override val primaryKey = PrimaryKey(id)
}

fun initDatabase() {
    // URL de Neon (toma la variable de entorno en Render o usa Neon directamente en local)
    val defaultNeonUrl = "postgresql://neondb_owner:npg_UmOlutFNw1x4@ep-odd-haze-bezpa95m-pooler.c-9.us-east-2.aws.neon.tech/neondb?sslmode=require"
    val rawUrl = System.getenv("DATABASE_URL")?.takeIf { it.isNotBlank() } ?: defaultNeonUrl

    val cleanUrl = rawUrl.removePrefix("jdbc:")
    val uri = URI(cleanUrl)
    val userInfo = uri.userInfo?.split(":")
    val dbUser = userInfo?.getOrNull(0) ?: "neondb_owner"
    val dbPassword = userInfo?.getOrNull(1) ?: ""
    val host = uri.host
    val port = if (uri.port != -1) uri.port else 5432
    val path = uri.path

    // Conserva los parámetros SSL obligatorios de Neon (?sslmode=require)
    val query = if (!uri.query.isNullOrBlank()) "?${uri.query}" else "?sslmode=require"
    val jdbcUrl = "jdbc:postgresql://$host:$port$path$query"

    println(">>> CONECTANDO A NEON POSTGRESQL: $jdbcUrl")

    Database.connect(
        url = jdbcUrl,
        driver = "org.postgresql.Driver",
        user = dbUser,
        password = dbPassword
    )

    transaction {
        // Crea todas las tablas si no existen
        SchemaUtils.create(UsersTable, ProductsTable, OrdersTable)

        // Usuarios semilla por rol para probar inmediatamente
        if (UsersTable.selectAll().empty()) {
            UsersTable.insert {
                it[username] = "admin"
                it[password] = "1234"
                it[role] = "ADMIN"
            }
            UsersTable.insert {
                it[username] = "supervisor"
                it[password] = "1234"
                it[role] = "SUPERVISOR"
            }
            UsersTable.insert {
                it[username] = "vendedor"
                it[password] = "1234"
                it[role] = "VENDEDOR"
            }
        }

        // Productos iniciales de ejemplo si la tabla está vacía
        if (ProductsTable.selectAll().empty()) {
            ProductsTable.insert {
                it[name] = "Pizza Pepperoni Grande"
                it[description] = "Queso mozzarella, salsa de tomate artesanal y pepperoni"
                it[price] = 189.0
                it[stock] = 25
                it[category] = "Pizzas"
            }
            ProductsTable.insert {
                it[name] = "Pizza Hawaiana Mediana"
                it[description] = "Jamón, piña en almíbar y extra queso"
                it[price] = 159.0
                it[stock] = 20
                it[category] = "Pizzas"
            }
        }
    }

    println(">>> BASE DE DATOS NEON INICIALIZADA CORRECTAMENTE <<<")
}