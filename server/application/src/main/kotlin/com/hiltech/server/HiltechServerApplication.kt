package com.hiltech.server

import com.hiltech.server.warehouse.provisionWarehouseManager
import com.hiltech.server.warehouse.provisionInventoryAdjustmentApprover
import com.hiltech.server.administration.provisionResponsibilityAdministrator
import com.hiltech.server.security.reconcileOrganizationMemberships
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.modulith.Modulith

@Modulith
@SpringBootApplication
class HiltechServerApplication

fun main(args: Array<String>) {
    if (args.firstOrNull() == "reconcile-organization-memberships") {
        reconcileOrganizationMemberships(args.drop(1))
        return
    }
    if (args.firstOrNull() == "provision-responsibility-administrator") {
        provisionResponsibilityAdministrator(args.drop(1))
        return
    }
    if (args.firstOrNull() == "extend-development-responsibility-ceiling") {
        provisionResponsibilityAdministrator(args.drop(1), extendDevelopmentCeiling = true)
        return
    }
    if (args.firstOrNull() == "provision-warehouse-manager") {
        provisionWarehouseManager(args.drop(1))
        return
    }
    if (args.firstOrNull() == "provision-inventory-adjustment-approver") {
        provisionInventoryAdjustmentApprover(args.drop(1))
        return
    }
    runApplication<HiltechServerApplication>(*args)
}
