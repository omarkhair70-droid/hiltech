package com.hiltech.shared.core.finance

import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlin.test.*

class FinanceFinancingReceiptNativeContractTest {
    private val org="11111111-2222-4333-8444-555555555555"
    private val id="22222222-3333-4444-8555-666666666666"
    private val draft=FinancingReceiptDraftDto(id,org,id,id,"100.25","EGP",id,"AGREEMENT-01","Synthetic source","OWNER_CAPITAL","BANK-01","2026-11-23")
    @Test fun receiptMustMatchCurrentOrganizationAndNeverInitiateTransfer(){
        assertTrue(financingReceiptDraftMatches(draft,org))
        assertFalse(financingReceiptDraftMatches(draft.copy(movementKind="PRINCIPAL_REPAY"),org))
        assertTrue(financingReceiptDraftMatches(draft.copy(movementKind="PRINCIPAL_REPAY",financingKind="OWNER_LOAN"),org))
        assertFalse(financingReceiptDraftMatches(draft.copy(movementKind="UNKNOWN"),org))
        assertFalse(financingReceiptDraftMatches(draft.copy(financingKind="SALES_REVENUE"),org))
        assertFalse(financingReceiptDraftMatches(draft.copy(organizationId=id),org))
        val prepared=FinancingReceiptStatusDto(draft,"PROPOSED",evidenceId=id)
        assertTrue(financingReceiptStatusMatches(prepared,org,id))
        assertFalse(financingReceiptStatusMatches(prepared.copy(bankTransferInitiated=true),org,id))
        assertFalse(financingReceiptStatusMatches(prepared.copy(state="RECORDED"),org,id))
        assertFalse(financingReceiptStatusMatches(prepared.copy(evidenceId=null),org,id))
        val recorded=prepared.copy(state="RECORDED",approvalRequestId=id,recordId=id)
        assertTrue(financingReceiptStatusMatches(recorded,org,id))
    }
    @Test fun selectedEvidenceMustBeSupportedPrivateDocument(){
        val file=ServiceSelectedFile("application/pdf","source.pdf",byteArrayOf(1,2,3),"a".repeat(64),"2026-11-23T08:00:00Z")
        assertTrue(financingFileValid(file))
        assertFalse(financingFileValid(file.copy(contentType="text/html")))
        assertFalse(financingFileValid(file.copy(sha256="unknown")))
        assertFalse(financingFileValid(file.copy(bytes=byteArrayOf())))
    }
}
