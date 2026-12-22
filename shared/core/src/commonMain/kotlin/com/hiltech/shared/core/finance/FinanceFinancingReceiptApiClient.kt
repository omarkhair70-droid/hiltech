package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.evidence.EvidenceMetadataDto
import com.hiltech.shared.core.evidence.ReserveEvidenceUploadRequestDto
import com.hiltech.shared.core.evidence.FinalizeEvidenceRequestDto
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable data class FinancingSourceChoiceDto(val id:String,val agreementReference:String,val funderReference:String,
    val financingKind:String,val currency:String,val remainingAmount:String)
@Serializable data class FinancingSourcePageDto(val organizationId:String,val offset:Int,val records:List<FinancingSourceChoiceDto>,val hasMore:Boolean,val movementKind:String="RECEIPT")
@Serializable data class FinancingBankChoiceDto(val id:String,val reference:String,val bookedOn:String,val bankName:String,val currency:String,val availableAmount:String)
@Serializable data class FinancingBankPageDto(val organizationId:String,val sourceId:String,val offset:Int,val records:List<FinancingBankChoiceDto>,val hasMore:Boolean,val movementKind:String="RECEIPT")
@Serializable data class FinancingReceiptBeginDto(val operationId:String,val financingSourceId:String,val bankStatementLineId:String,val amount:String,val movementKind:String="RECEIPT")
@Serializable data class FinancingReceiptDraftDto(val id:String,val organizationId:String,val sourceId:String,val bankLineId:String,
    val amount:String,val currency:String,val preparedBy:String,val agreementReference:String?=null,val funderReference:String?=null,
    val financingKind:String?=null,val bankReference:String?=null,val bookedOn:String?=null,val movementKind:String="RECEIPT")
@Serializable data class FinancingReceiptPrepareDto(val operationId:String,val evidenceId:String,val evidenceSha256:String)
@Serializable data class FinancingReceiptOperationDto(val operationId:String)
@Serializable data class FinancingReceiptStatusDto(val draft:FinancingReceiptDraftDto,val state:String,
    val approvalRequestId:String?=null,val recordId:String?=null,val evidenceId:String?=null,val replayed:Boolean=false,
    val bankTransferInitiated:Boolean=false)
private val financingSourceKinds=setOf("OWNER_CAPITAL","OWNER_LOAN","EXTERNAL_LOAN")
private val financingMovementKinds=setOf("RECEIPT","PRINCIPAL_REPAY")
private fun financingCurrency(value:String)=value.matches(Regex("[A-Z]{3}"))
private fun financingId(value:String):String=value.also{require(financeLookupIdIsUuid(it))}
internal fun financingReceiptDraftMatches(d:FinancingReceiptDraftDto,org:String):Boolean=
    d.organizationId.equals(org,true)&&listOf(d.id,d.sourceId,d.bankLineId,d.preparedBy).all(::financeLookupIdIsUuid)&&
    settlementCanonicalAmount(d.amount)!=null&&financingCurrency(d.currency)&&d.financingKind in financingSourceKinds&&d.movementKind in financingMovementKinds&&
    (d.movementKind!="PRINCIPAL_REPAY"||d.financingKind in setOf("OWNER_LOAN","EXTERNAL_LOAN"))&&
    !d.agreementReference.isNullOrBlank()&&!d.funderReference.isNullOrBlank()&&!d.bankReference.isNullOrBlank()&&
    d.bookedOn?.let(::financeValidCalendarDate)==true
internal fun financingReceiptStatusMatches(s:FinancingReceiptStatusDto,org:String,id:String?=null):Boolean=
    financingReceiptDraftMatches(s.draft,org)&&(id==null||s.draft.id.equals(id,true))&&!s.bankTransferInitiated&&
    s.state in setOf("DRAFT","PROPOSED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED","CANCELLED","STALE","RECORDED")&&
    listOfNotNull(s.approvalRequestId,s.recordId,s.evidenceId).all(::financeLookupIdIsUuid)&&
    (s.state=="RECORDED")== (s.recordId!=null)&&
    (s.state !in setOf("PENDING","APPROVED","REJECTED","RECORDED")||s.approvalRequestId!=null)&&
    (s.state !in setOf("PROPOSED","PENDING","APPROVED","REJECTED","RECORDED")||s.evidenceId!=null)
internal fun financingFileValid(file:ServiceSelectedFile):Boolean=
    file.contentType in setOf("application/pdf","image/jpeg","image/png")&&file.bytes.size in 1..(10*1024*1024)&&
        file.sha256.matches(Regex("[a-f0-9]{64}"))&&file.originalFileName.isNotBlank()&&file.capturedAt.isNotBlank()

class FinanceFinancingReceiptApiClient(private val api:HiltechApiClient,
    private val json:Json=Json{ignoreUnknownKeys=true;explicitNulls=false}){
    private fun base(org:String)="/v1/finance/organizations/"+financingId(org)+"/financing-receipts"
    private fun options(installation:String,operation:String?=null)=HiltechRequestOptions(installationId=installation,idempotencyKey=operation)
    suspend fun sources(org:String,offset:Int,installation:String,movement:String="RECEIPT"):FinancingSourcePageDto{
        require(offset in 0..1_000_000&&movement in financingMovementKinds)
        return api.request(HttpMethod.Get,base(org)+"/source-choices?offset="+offset+"&movementKind="+movement,options(installation),
            decode={json.decodeFromString<FinancingSourcePageDto>(it)}).also{p->
            check(p.organizationId.equals(org,true)&&p.movementKind==movement&&p.offset==offset&&p.records.size<=50&&
                p.records.map{it.id.lowercase()}.distinct().size==p.records.size&&p.records.all{r->
                    financeLookupIdIsUuid(r.id)&&r.agreementReference.isNotBlank()&&r.funderReference.isNotBlank()&&
                    r.financingKind in financingSourceKinds&&(movement!="PRINCIPAL_REPAY"||r.financingKind!="OWNER_CAPITAL")&&financingCurrency(r.currency)&&settlementCanonicalAmount(r.remainingAmount)!=null})}
    }
    suspend fun banks(org:String,source:String,offset:Int,installation:String,movement:String="RECEIPT"):FinancingBankPageDto{
        require(offset in 0..1_000_000&&movement in financingMovementKinds)
        return api.request(HttpMethod.Get,base(org)+"/bank-choices?sourceId="+financingId(source)+"&offset="+offset+"&movementKind="+movement,options(installation),
            decode={json.decodeFromString<FinancingBankPageDto>(it)}).also{p->
            check(p.organizationId.equals(org,true)&&p.sourceId.equals(source,true)&&p.movementKind==movement&&p.offset==offset&&p.records.size<=50&&
                p.records.map{it.id.lowercase()}.distinct().size==p.records.size&&p.records.all{r->
                    financeLookupIdIsUuid(r.id)&&r.reference.isNotBlank()&&r.bankName.isNotBlank()&&financeValidCalendarDate(r.bookedOn)&&
                    financingCurrency(r.currency)&&settlementCanonicalAmount(r.availableAmount)!=null})}
    }
    suspend fun begin(org:String,input:FinancingReceiptBeginDto,installation:String):FinancingReceiptDraftDto{
        require(listOf(input.operationId,input.financingSourceId,input.bankStatementLineId).all(::financeLookupIdIsUuid))
        require(settlementCanonicalAmount(input.amount)!=null&&input.movementKind in financingMovementKinds)
        return api.request(HttpMethod.Post,base(org),options(installation,input.operationId),
            requestBody=json.encodeToString(FinancingReceiptBeginDto.serializer(),input),decode={json.decodeFromString<FinancingReceiptDraftDto>(it)}).also{d->
            check(financingReceiptDraftMatches(d,org)&&d.sourceId.equals(input.financingSourceId,true)&&d.bankLineId.equals(input.bankStatementLineId,true)&&
                settlementCanonicalAmount(d.amount)==settlementCanonicalAmount(input.amount)&&d.movementKind==input.movementKind)}
    }
    suspend fun prepare(org:String,draft:FinancingReceiptDraftDto,input:FinancingReceiptPrepareDto,installation:String):FinancingReceiptStatusDto{
        require(financingReceiptDraftMatches(draft,org)&&listOf(input.operationId,input.evidenceId).all(::financeLookupIdIsUuid)&&
            input.evidenceSha256.matches(Regex("[a-f0-9]{64}")))
        return api.request(HttpMethod.Post,base(org)+"/"+draft.id+"/prepare",options(installation,input.operationId),
            requestBody=json.encodeToString(FinancingReceiptPrepareDto.serializer(),input),decode={json.decodeFromString<FinancingReceiptStatusDto>(it)}).also{s->
            check(financingReceiptStatusMatches(s,org,draft.id)&&s.draft==draft&&s.evidenceId.equals(input.evidenceId,true))}
    }
    private suspend fun command(org:String,id:String,operation:String,action:String,installation:String):FinancingReceiptStatusDto=
        api.request(HttpMethod.Post,base(org)+"/"+financingId(id)+"/"+action,options(installation,financingId(operation)),
            requestBody=json.encodeToString(FinancingReceiptOperationDto.serializer(),FinancingReceiptOperationDto(operation)),
            decode={json.decodeFromString<FinancingReceiptStatusDto>(it)}).also{check(financingReceiptStatusMatches(it,org,id))}
    suspend fun review(org:String,id:String,operation:String,installation:String)=command(org,id,operation,"request-review",installation)
    suspend fun record(org:String,id:String,operation:String,installation:String)=command(org,id,operation,"record",installation)
    suspend fun status(org:String,id:String,installation:String):FinancingReceiptStatusDto=
        api.request(HttpMethod.Get,base(org)+"/"+financingId(id),options(installation),
            decode={json.decodeFromString<FinancingReceiptStatusDto>(it)}).also{check(financingReceiptStatusMatches(it,org,id))}
    private suspend fun list(org:String,installation:String,path:String):List<FinancingReceiptStatusDto> =
        api.request(HttpMethod.Get,base(org)+"/"+path,options(installation),
            decode={json.decodeFromString(ListSerializer(FinancingReceiptStatusDto.serializer()),it)}).also{rows->
            check(rows.size<=100&&rows.all{financingReceiptStatusMatches(it,org)}&&rows.map{it.draft.id.lowercase()}.distinct().size==rows.size)}
    suspend fun mine(org:String,installation:String)=list(org,installation,"mine")
    suspend fun operatorQueue(org:String,installation:String)=list(org,installation,"operator-queue").also{rows->
        check(rows.all{it.state=="APPROVED"&&it.recordId==null})}
}

internal fun financingProofMatches(meta:EvidenceMetadataDto,draft:FinancingReceiptDraftDto,file:ServiceSelectedFile):Boolean=
    financeLookupIdIsUuid(meta.evidenceId)&&financeLookupIdIsUuid(meta.uploadSessionId)&&
        meta.targetId.equals(draft.id,true)&&meta.targetType=="FINANCE_FINANCING_RECEIPT"&&
        meta.evidenceTypeCode=="FINANCE_FINANCING_RECEIPT"&&meta.evidenceRequirementKey=="FINANCE_FINANCING_RECEIPT_BINARY"&&
        meta.classificationCode=="HIGHLY_RESTRICTED"&&meta.clientVisibilityMode=="INTERNAL_ONLY"&&
        meta.contentType==file.contentType&&meta.sha256==file.sha256&&meta.sizeBytes==file.bytes.size.toLong()

internal suspend fun uploadFinancingProof(evidence:EvidenceApiClient,draft:FinancingReceiptDraftDto,file:ServiceSelectedFile,
    reserveOp:String,finalizeOp:String,installation:String):EvidenceMetadataDto{
    require(financingFileValid(file)&&financeLookupIdIsUuid(draft.id)&&financeLookupIdIsUuid(reserveOp)&&
        financeLookupIdIsUuid(finalizeOp)&&reserveOp!=finalizeOp)
    val r=evidence.reserve(ReserveEvidenceUploadRequestDto(operationId=reserveOp,targetType="FINANCE_FINANCING_RECEIPT",
        targetId=draft.id,evidenceRequirementKey="FINANCE_FINANCING_RECEIPT_BINARY",evidenceTypeCode="FINANCE_FINANCING_RECEIPT",
        contentType=file.contentType,originalFileName=file.originalFileName,sizeBytes=file.bytes.size.toLong(),
        expectedSha256=file.sha256,capturedAt=file.capturedAt),installation)
    check(financingProofMatches(r.evidence,draft,file))
    if(r.evidence.storageState=="READY")return r.evidence
    check(r.evidence.storageState=="RESERVED")
    evidence.uploadBytes(r.upload,file.contentType,file.bytes)
    val result=evidence.finalize(r.evidence.evidenceId,FinalizeEvidenceRequestDto(finalizeOp,r.evidence.uploadSessionId,
        file.sha256,file.bytes.size.toLong()),installation).evidence
    check(financingProofMatches(result,draft,file)&&result.evidenceId==r.evidence.evidenceId&&result.storageState=="READY")
    return result
}
