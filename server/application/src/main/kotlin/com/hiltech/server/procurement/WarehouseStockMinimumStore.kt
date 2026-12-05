package com.hiltech.server.procurement

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

data class WarehouseStockMinimum(val version: Long, val quantity: BigDecimal?, val unitCode: String)

@Repository
class WarehouseStockMinimumStore(private val jdbc: JdbcTemplate) {
    fun current(org: UUID, location: UUID, item: UUID): WarehouseStockMinimum? = jdbc.query(
        """
        SELECT version, minimum_quantity, unit_code FROM warehouse_stock_minimum_revision
        WHERE organization_id = ? AND storage_location_id = ? AND stock_item_id = ?
        ORDER BY version DESC LIMIT 1
        """.trimIndent(),
        { row, _ -> WarehouseStockMinimum(row.getLong(1), row.getBigDecimal(2), row.getString(3)) }, org, location, item,
    ).singleOrNull()

    fun lockLocation(org: UUID, location: UUID): Boolean = jdbc.query(
        "SELECT id FROM storage_location WHERE id = ? AND organization_id = ? FOR UPDATE",
        { row, _ -> row.getObject(1, UUID::class.java) }, location, org,
    ).singleOrNull() == location

    fun append(
        id: UUID, operation: UUID, org: UUID, location: UUID, item: UUID, rule: WarehouseStockMinimum,
        actor: UUID, whenRecorded: Instant, reason: String,
    ) {
        check(jdbc.update(
            """
            INSERT INTO warehouse_stock_minimum_revision
                (id, operation_id, organization_id, storage_location_id, stock_item_id, version, minimum_quantity,
                 unit_code, recorded_by, recorded_at, reason)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            id, operation, org, location, item, rule.version, rule.quantity, rule.unitCode,
            actor, whenRecorded.atOffset(ZoneOffset.UTC), reason,
        ) == 1)
    }
}
