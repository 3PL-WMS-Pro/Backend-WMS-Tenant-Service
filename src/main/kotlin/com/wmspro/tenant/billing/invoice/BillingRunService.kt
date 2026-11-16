package com.wmspro.tenant.billing.invoice

import com.wmspro.common.external.freighai.client.CancelResult
import com.wmspro.common.external.freighai.client.FreighAiChargeTypeClient
import com.wmspro.common.external.freighai.client.FreighAiInvoiceClient
import com.wmspro.common.external.freighai.client.InvoiceCreationResult
import com.wmspro.common.external.freighai.dto.CreateFreighAiInvoiceRequest
import com.wmspro.common.external.freighai.dto.FreighAiChargeType
import com.wmspro.common.external.freighai.dto.FreighAiInvoiceLineItem
import com.wmspro.tenant.billing.adjustment.MovementCostAdjustment
import com.wmspro.tenant.billing.adjustment.MovementCostAdjustmentService
import com.wmspro.tenant.billing.catalog.ServiceCatalog
import com.wmspro.tenant.billing.catalog.ServiceCatalogRepository
import com.wmspro.tenant.billing.costs.TenantOperationalCosts
import com.wmspro.tenant.billing.costs.TenantOperationalCostsService
import com.wmspro.tenant.billing.defaults.TenantBillingDefaults
import com.wmspro.tenant.billing.defaults.TenantBillingDefaultsService
import com.wmspro.tenant.billing.invoice.aggregator.AggregatedServiceLine
import com.wmspro.tenant.billing.invoice.aggregator.CountingRules
import com.wmspro.tenant.billing.invoice.aggregator.InboundMovementResult
import com.wmspro.tenant.billing.invoice.aggregator.MovementAggregator
import com.wmspro.tenant.billing.invoice.aggregator.OccupancyAggregator
import com.wmspro.tenant.billing.invoice.aggregator.OccupancyContribution
import com.wmspro.tenant.billing.invoice.aggregator.OccupancyContributionKind
import com.wmspro.tenant.billing.invoice.aggregator.OccupancyResult
import com.wmspro.tenant.billing.invoice.aggregator.OutboundMovementResult
import com.wmspro.tenant.billing.invoice.aggregator.ServiceLogAggregator
import com.wmspro.tenant.billing.invoice.aggregator.WarehouseAttribution
import com.wmspro.tenant.billing.invoice.cascade.WmsInternalCascadeClient
import com.wmspro.tenant.billing.profile.CustomerBillingProfile
import com.wmspro.tenant.billing.profile.CustomerBillingProfileRepository
import com.wmspro.tenant.billing.profile.ProjectRate
import com.wmspro.tenant.billing.profile.WarehouseRate
import com.wmspro.tenant.billing.snapshot.BillingRunCostSnapshot
import com.wmspro.tenant.billing.snapshot.BillingRunCostSnapshotRepository
import com.wmspro.tenant.billing.snapshot.CostAdjustmentSnapshot
import com.wmspro.tenant.billing.snapshot.SnapshotRef
import com.wmspro.tenant.billing.snapshot.SnapshotSourceType
import com.wmspro.tenant.billing.warehousejob.orchestration.WarehouseJobGenerationService
import com.wmspro.tenant.dto.GetOrAssignRequestItem
import com.wmspro.tenant.repository.AccountIdMappingRepository
import com.wmspro.tenant.service.AccountIdMappingService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import com.wmspro.common.utils.DocumentTime
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.security.MessageDigest

/**
 * BillingRunService — orchestrates the per-(customer, month) billing run.
 *
 * Lifecycle:
 *  1. **preview** — runs the three aggregators, returns a [BillingPreviewResponse]
 *     with line projections + data-quality warnings. No persistence; caller
 *     uses this to populate Phase 6's pre-billing modal.
 *  2. **generate** — full submission flow:
 *      a. Idempotency: short-circuit if WmsBillingInvoice exists in
 *         {DRAFT, SUBMITTED, SUBMISSION_FAILED-with-FreighAi-binding}.
 *      b. Run aggregators, resolve rates from BillingProfile, compute totals.
 *      c. Pre-create WmsBillingInvoice in DRAFT.
 *      d. Lock-cascade (ServiceLog → GRN → GIN). On cascade fail, abort
 *         and clean up.
 *      e. Query FreighAi by referenceNo (idempotency layer 2).
 *      f. POST CreateInvoiceRequest to FreighAi.
 *      g. On success → save SUBMITTED with FreighAi binding.
 *         On failure → rollback locks, save SUBMISSION_FAILED.
 *  3. **cancel** — cancels FreighAi invoice + clears lock cascade. Status
 *     goes to CANCELLED. Source records become eligible for re-billing.
 *
 * Auth: caller passes the FreighAi JWT (`authToken`). Cron will obtain a
 * service-account JWT in Phase 10; admin-triggered runs forward the
 * caller's JWT. Same pattern as CustomerMasterProxyService.
 */
@Service
class BillingRunService(
    private val invoiceRepository: WmsBillingInvoiceRepository,
    private val billingProfileRepository: CustomerBillingProfileRepository,
    private val catalogRepository: ServiceCatalogRepository,
    private val accountIdMappingService: AccountIdMappingService,
    private val accountIdMappingRepository: AccountIdMappingRepository,
    private val occupancyAggregator: OccupancyAggregator,
    private val movementAggregator: MovementAggregator,
    private val serviceLogAggregator: ServiceLogAggregator,
    private val freighAiInvoiceClient: FreighAiInvoiceClient,
    private val freighAiChargeTypeClient: FreighAiChargeTypeClient,
    private val cascadeClient: WmsInternalCascadeClient,
    private val tenantBillingDefaultsService: TenantBillingDefaultsService,
    private val tenantOperationalCostsService: TenantOperationalCostsService,
    private val costSnapshotRepository: BillingRunCostSnapshotRepository,
    private val movementCostAdjustmentService: MovementCostAdjustmentService,
    private val warehouseJobGenerationService: WarehouseJobGenerationService,
    private val customerNameResolver: CustomerNameResolver,
    private val supplierExpenses: com.wmspro.tenant.billing.adjustment.SupplierExpenseService,
    private val supplierExpenseSync: com.wmspro.tenant.billing.adjustment.SupplierExpenseSyncService,
    private val warehouseAttribution: WarehouseAttribution,
    private val invoiceIndexMigration: BillingInvoiceIndexMigration,
    private val discardedInvoices: DiscardedBillingInvoices
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Value("\${app.external-api.freighai.aed-currency-id:CUR-AED}")
    private lateinit var aedCurrencyId: String

    /**
     * First billing month counted pallet-wise (see [CountingRules]). Earlier months keep the
     * rules they were invoiced under, so re-running or previewing them reproduces the invoice.
     */
    @Value("\${app.billing.pallet-wise-counting-from:2026-10}")
    private lateinit var palletWiseCountingFrom: String

    // ──────────────────────────────────────────────────────────────────
    // Preview
    // ──────────────────────────────────────────────────────────────────

    fun preview(
        customerId: Long,
        billingMonth: String,
        authToken: String,
        countingRules: CountingRules? = null
    ): BillingPreviewResponse {
        val ym = YearMonth.parse(billingMonth)
        // Phase G: a (customer, month) may now span multiple invoices (one per
        // project). "Already generated" if ANY invoice for this customer/month
        // is in SUBMITTED or DRAFT — preview surfaces the first such for ID.
        val existingList = invoiceRepository.findAllByCustomerIdAndBillingMonth(customerId, billingMonth)
        val firstActive = existingList.firstOrNull {
            it.status == BillingInvoiceStatus.SUBMITTED || it.status == BillingInvoiceStatus.DRAFT
        }
        val alreadyGenerated = firstActive != null

        val contexts = buildContexts(customerId, ym, authToken, countingRules)
            ?: return emptyPreview(customerId, billingMonth, alreadyGenerated, firstActive?.billingInvoiceId,
                blocker = "No active billing profile for customer $customerId")

        // Invoiced per warehouse, the preview shows every warehouse's lines together; each line
        // carries its warehouse so the screen can group them into the invoices they will become.
        val warnings = contexts.flatMap { it.warnings }.distinct()
        return BillingPreviewResponse(
            customerId = customerId,
            billingMonth = billingMonth,
            storageLines = contexts.flatMap { it.storageLines },
            movementLines = contexts.flatMap { it.movementLines },
            serviceLines = contexts.flatMap { it.serviceLines },
            subtotal = contexts.fold(BigDecimal.ZERO) { acc, c -> acc.add(c.subtotal) },
            totalVat = contexts.fold(BigDecimal.ZERO) { acc, c -> acc.add(c.totalVat) },
            grandTotal = contexts.fold(BigDecimal.ZERO) { acc, c -> acc.add(c.grandTotal) },
            minimumChargeApplied = contexts.mapNotNull { it.minimumChargeApplied }
                .takeIf { it.isNotEmpty() }
                ?.fold(BigDecimal.ZERO, BigDecimal::add),
            dataQualityWarnings = warnings,
            canGenerate = !alreadyGenerated && warnings.none { it.severity == WarningSeverity.BLOCKER },
            alreadyGenerated = alreadyGenerated,
            existingInvoiceId = firstActive?.billingInvoiceId,
            supplierExpenses = contexts.flatMap { it.supplierExpenses },
            invoicePerWarehouse = contexts.first().profile.invoicePerWarehouse,
            countingRules = contexts.first().countingRules
        )
    }

    // ──────────────────────────────────────────────────────────────────
    // Generate
    // ──────────────────────────────────────────────────────────────────

    /**
     * Phase G — emits one invoice per project bucket for a (customer, month).
     * Customers with no projects → 1 default invoice. Customers with N
     * projects + optional untagged activity → up to N+1 invoices. Each per-
     * project invoice is independently locked, posted to FreighAi, and saved.
     *
     * Idempotency is per (customerId, projectCode, billingMonth). Re-running
     * with new project tags creates additional invoices without disturbing
     * already-SUBMITTED ones.
     */
    fun generate(
        customerId: Long,
        billingMonth: String,
        triggeredBy: String,
        authToken: String
    ): List<WmsBillingInvoice> {
        val ym = YearMonth.parse(billingMonth)
        // Before any write: a second warehouse invoice for the same month would otherwise collide
        // with the old one-invoice-per-project unique index.
        invoiceIndexMigration.ensure()
        val contexts = buildContexts(customerId, ym, authToken)
            ?: throw IllegalStateException("No active billing profile for customer $customerId")

        val blockers = contexts.flatMap { it.warnings }.filter { it.severity == WarningSeverity.BLOCKER }.distinct()
        if (blockers.isNotEmpty()) {
            val msgs = blockers.joinToString("; ") { it.message }
            throw IllegalStateException("Billing run blocked by data quality issues: $msgs")
        }

        if (contexts.all { it.isEmpty() }) {
            val existing = invoiceRepository.findAllByCustomerIdAndBillingMonth(customerId, billingMonth)
                .filter { it.generationContractVersion == "WAREHOUSE_JOB_V1" }
            if (existing.isNotEmpty()) return existing
            throw IllegalStateException(
                "No billable activity for customer $customerId in $billingMonth — nothing to invoice."
            )
        }

        val results = mutableListOf<WmsBillingInvoice>()
        // One context per warehouse when invoiced per warehouse, otherwise one in total.
        for (context in contexts.filterNot { it.isEmpty() }) {
            // Determine the set of project buckets to emit invoices for. Union of
            // distinct projectCodes across all line types — null is the "default"
            // bucket and gets its own invoice when there's any untagged activity.
            val projectCodes: Set<String?> =
                context.storageLines.map { it.projectCode }.toSet() +
                context.movementLines.map { it.projectCode }.toSet() +
                context.serviceLines.map { it.projectCode }.toSet() + context.supplierExpenses.map { it.projectCode }.toSet()

            // Sort for deterministic output: null (default) first, then projects
            // A→Z. Project codes match `^[A-Z][A-Z0-9_]*$` so empty-string sorts
            // before any of them lexicographically.
            val ordered = projectCodes.sortedBy { it ?: "" }

            for (projectCode in ordered) {
                val invoice = generateForOneProject(
                    customerId = customerId,
                    projectCode = projectCode,
                    billingMonth = billingMonth,
                    triggeredBy = triggeredBy,
                    authToken = authToken,
                    fullContext = context
                )
                if (invoice != null) {
                    results += invoice
                    supplierExpenseSync.syncMonth(invoice, authToken)
                }
            }
        }

        if (results.isEmpty()) {
            throw IllegalStateException(
                "No billable activity for customer $customerId in $billingMonth — nothing to invoice."
            )
        }
        return results
    }

    /**
     * Phase G — generate exactly one per-project invoice. Returns null when
     * the slice is empty (no lines for this project). Throws on hard
     * failures (lock cascade, FreighAi rejection, etc.); other projects in
     * the parent loop continue.
     */
    @Transactional
    private fun generateForOneProject(
        customerId: Long,
        projectCode: String?,
        billingMonth: String,
        triggeredBy: String,
        authToken: String,
        fullContext: BillingContext
    ): WmsBillingInvoice? {
        // Slice the full context down to just this project's lines.
        val sliceStorage = fullContext.storageLines.filter { it.projectCode == projectCode }
        val sliceMovement = fullContext.movementLines.filter { it.projectCode == projectCode }
        val sliceService = fullContext.serviceLines.filter { it.projectCode == projectCode }
        val sliceExpenses = fullContext.supplierExpenses.filter { it.projectCode == projectCode }
        if (sliceStorage.isEmpty() && sliceMovement.isEmpty() && sliceService.isEmpty() && sliceExpenses.isEmpty()) return null

        val subtotal = (sliceStorage.sumOf { it.amount }
            + sliceMovement.sumOf { it.amount }
            + sliceService.sumOf { it.amount }).setScale(2, RoundingMode.HALF_UP)
        val totalVat = (sliceStorage.sumOf { it.vatAmount }
            + sliceMovement.sumOf { it.vatAmount }
            + sliceService.sumOf { it.vatAmount }).setScale(2, RoundingMode.HALF_UP)
        val grandTotal = subtotal.add(totalVat).setScale(2, RoundingMode.HALF_UP)
        // Phase H: the minimum is a customer-level concept that always lands
        // on the default-bucket invoice (projectCode=null). Per-project
        // invoices never inherit it. Pulled directly from the build-time
        // value rather than re-derived from the (now-collapsed) line.
        val sliceMinimumApplied = if (projectCode == null) fullContext.minimumChargeApplied else null

        // Resolve a human-readable project label from any line that carries it
        // (storage and movement lines do; services don't track it).
        val projectLabel = sliceStorage.firstOrNull { it.projectLabel != null }?.projectLabel
            ?: sliceMovement.firstOrNull { it.projectLabel != null }?.projectLabel

        // Idempotency: per (customer, project, warehouse, month). The warehouse is null unless the
        // customer is invoiced per warehouse, which leaves every other customer's key unchanged.
        val warehouseId = fullContext.warehouseId
        var tupleWasLegacy = false
        invoiceRepository.findByCustomerIdAndProjectCodeAndWarehouseIdAndBillingMonth(customerId, projectCode, warehouseId, billingMonth)?.let { existing ->
            if (existing.generationContractVersion == "WAREHOUSE_JOB_V1") {
                logger.info("generate: idempotent V1 return for ({}, {}, {})", customerId, projectCode ?: "default", billingMonth)
                return existing
            }
            tupleWasLegacy = true
            if (existing.status == BillingInvoiceStatus.SUBMITTED) {
                logger.info(
                    "generate: idempotent return for ({}, {}, {}) → {}",
                    customerId, projectCode ?: "default", billingMonth, existing.billingInvoiceId
                )
                return existing
            }
            if (existing.status == BillingInvoiceStatus.DRAFT) {
                throw IllegalStateException(
                    "WmsBillingInvoice ${existing.billingInvoiceId} (${projectCode ?: "default"}) is mid-flight. " +
                    "Wait for the in-flight run or cancel it before retrying."
                )
            }
            if (existing.status == BillingInvoiceStatus.SUBMISSION_FAILED && existing.freighaiInvoiceId != null) {
                throw IllegalStateException(
                    "Previous attempt for ($customerId, ${projectCode ?: "default"}, $billingMonth) created " +
                    "FreighAi invoice ${existing.freighaiInvoiceId} but cascade failed. Cancel via " +
                    "billing-runs/cancel/${existing.billingInvoiceId} before regenerating."
                )
            }
            // CANCELLED or SUBMISSION_FAILED without FreighAi binding → safe to overwrite.
            invoiceRepository.deleteById(existing.billingInvoiceId)
        }

        // The routing decision is made once, before any claim/write. Existing
        // unmarked tuples remain legacy even if their row is deleted as part
        // of the existing retry semantics above.
        val useWarehouseJobV1 = !tupleWasLegacy
        // A month whose earlier invoice was discarded still has that invoice's cancelled Sales
        // Invoice and Warehouse Job in FreighAI under the original identity, so the regeneration
        // takes its own: the second is R2, the third R3. Null for a first generation.
        val regeneration = if (useWarehouseJobV1) {
            discardedInvoices.countFor(customerId, projectCode, warehouseId, billingMonth).takeIf { it > 0 }?.plus(1)
        } else {
            null
        }
        // The warehouse and regeneration are appended only when present, so ids and references of
        // every other invoice stay byte-identical to before.
        val billingInvoiceId = if (useWarehouseJobV1) {
            "wmsinv_${stableHash("$customerId|${projectCode ?: "DEFAULT"}|$billingMonth" + (warehouseId?.let { "|$it" } ?: "") + (regeneration?.let { "|R$it" } ?: "")).take(16)}"
        } else {
            "wmsinv_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        }
        val referenceNo = "WMS-$customerId-${projectCode ?: "default"}-$billingMonth" + (warehouseId?.let { "-$it" } ?: "") +
            (regeneration?.let { "-R$it" } ?: "")

        // Pre-create DRAFT row.
        val now = Instant.now()
        var draft = WmsBillingInvoice(
            billingInvoiceId = billingInvoiceId,
            customerId = customerId,
            projectCode = projectCode,
            warehouseId = warehouseId,
            billingMonth = billingMonth,
            status = BillingInvoiceStatus.DRAFT,
            storageLines = sliceStorage,
            movementLines = sliceMovement,
            serviceLines = sliceService,
            subtotal = subtotal,
            totalVat = totalVat,
            grandTotal = grandTotal,
            minimumChargeApplied = sliceMinimumApplied,
            freighaiReferenceNo = referenceNo,
            generatedAt = now,
            generatedBy = triggeredBy,
            submissionAttempts = emptyList()
        )
        // Lock/claim only this slice's GRN/GIN/ServiceLog IDs.
        val grnIds = sliceMovement.filter { it.direction == MovementDirection.INBOUND }
            .flatMap { it.sourceRecordIds }.distinct()
        val ginIds = sliceMovement.filter { it.direction == MovementDirection.OUTBOUND }
            .flatMap { it.sourceRecordIds }.distinct()
        val serviceLogIds = sliceService.flatMap { it.serviceLogIds }.distinct()

        // Slice context for FreighAi line item generation + cost snapshot writes.
        val sliceContext = fullContext.copy(
            supplierExpenses = sliceExpenses,
            storageLines = sliceStorage,
            movementLines = sliceMovement,
            serviceLines = sliceService,
            subtotal = subtotal,
            totalVat = totalVat,
            grandTotal = grandTotal,
            minimumChargeApplied = sliceMinimumApplied
        )

        if (useWarehouseJobV1) {
            val prepared = buildCostSnapshots(billingInvoiceId, customerId, billingMonth, sliceContext)
            val customerName = customerNameResolver.resolve(setOf(customerId), authToken)[customerId]
                ?: throw IllegalStateException("Warehouse Job generation could not resolve customer name for customerId=$customerId")
            val freighAiCustomerId = accountIdMappingRepository.findById(customerId).orElse(null)?.freighaiCustomerId
                ?: throw IllegalStateException("No FreighAi customerId mapping for customerId=$customerId")
            return warehouseJobGenerationService.generateNewTuple(
                candidateInvoice = draft,
                candidateSnapshots = prepared.snapshots,
                movementAdjustmentIds = prepared.adjustmentIds,
                customerName = customerName,
                freighAiCustomerId = freighAiCustomerId,
                currencyId = aedCurrencyId,
                authToken = authToken,
                correlationId = "wjgen-${UUID.randomUUID()}"
            )
        }

        // Legacy path begins only after the immutable cutover decision above.
        draft = invoiceRepository.save(draft)

        val cascadeOutcome = cascadeClient.setLocks(
            billingInvoiceId = billingInvoiceId,
            billingMonth = billingMonth,
            receivingRecordIds = grnIds,
            fulfillmentIds = ginIds,
            serviceLogIds = serviceLogIds,
            authToken = authToken
        )
        if (!cascadeOutcome.isAllSuccess()) {
            cascadeClient.clearLocks(grnIds, ginIds, serviceLogIds, authToken)
            invoiceRepository.save(
                draft.copy(
                    status = BillingInvoiceStatus.SUBMISSION_FAILED,
                    submissionAttempts = draft.submissionAttempts + SubmissionAttempt(
                        attemptedAt = Instant.now(),
                        success = false,
                        errorMessage = "Lock cascade failed: ${cascadeOutcome.summary()}"
                    )
                )
            )
            throw IllegalStateException(
                "Lock cascade failed for ${projectCode ?: "default"} (${cascadeOutcome.summary()}); marked as SUBMISSION_FAILED."
            )
        }

        val existingFreighai = freighAiInvoiceClient.findInvoiceByReferenceNo(referenceNo, authToken)
        val freighaiInvoiceId: String
        val freighaiInvoiceNo: String
        val freighaiVoucherId: String?
        var freighaiStatusAtSubmit: String? = null
        var freighaiInvoiceDateAtSubmit: LocalDate? = null
        var freighaiDueDateAtSubmit: LocalDate? = null
        var freighaiOutstandingAtSubmit: java.math.BigDecimal? = null

        if (existingFreighai != null) {
            if (existingFreighai.currentStatus?.equals("CANCELLED", ignoreCase = true) == true) {
                cascadeClient.clearLocks(grnIds, ginIds, serviceLogIds, authToken)
                invoiceRepository.save(
                    draft.copy(
                        status = BillingInvoiceStatus.SUBMISSION_FAILED,
                        submissionAttempts = draft.submissionAttempts + SubmissionAttempt(
                            attemptedAt = Instant.now(),
                            success = false,
                            errorMessage = "FreighAi invoice ${existingFreighai.invoiceId} for referenceNo=$referenceNo is CANCELLED; cannot adopt"
                        )
                    )
                )
                throw IllegalStateException(
                    "FreighAi invoice ${existingFreighai.invoiceId} (${existingFreighai.invoiceNo}) " +
                    "for referenceNo=$referenceNo is in CANCELLED state. Cannot adopt a cancelled invoice."
                )
            }
            logger.warn(
                "FreighAi already has invoice {} ({}) for referenceNo={}; adopting instead of duplicating.",
                existingFreighai.invoiceId, existingFreighai.invoiceNo, referenceNo
            )
            freighaiInvoiceId = existingFreighai.invoiceId
            freighaiInvoiceNo = existingFreighai.invoiceNo
            freighaiVoucherId = existingFreighai.voucherId
            freighaiStatusAtSubmit = existingFreighai.currentStatus
            freighaiOutstandingAtSubmit = existingFreighai.outstandingAmount
        } else {
            val freighaiCustomerId = accountIdMappingRepository.findById(customerId).orElse(null)?.freighaiCustomerId
                ?: run {
                    cascadeClient.clearLocks(grnIds, ginIds, serviceLogIds, authToken)
                    invoiceRepository.save(draft.copy(
                        status = BillingInvoiceStatus.SUBMISSION_FAILED,
                        submissionAttempts = draft.submissionAttempts + SubmissionAttempt(
                            attemptedAt = Instant.now(),
                            success = false,
                            errorMessage = "No FreighAi customerId mapping for customerId=$customerId"
                        )
                    ))
                    throw IllegalStateException("No FreighAi customerId mapping for customerId=$customerId")
                }

            // Phase G: narration carries the project so the FreighAi invoice
            // header surfaces it without WMS-side context.
            val narration = (if (projectCode != null) {
                val labelOrCode = projectLabel ?: projectCode
                "WMS charges for project $labelOrCode — $billingMonth"
            } else {
                "WMS charges (default) — $billingMonth"
            }) + (fullContext.warehouseName?.let { " — $it" } ?: "")

            val request = CreateFreighAiInvoiceRequest(
                // The last day of the month billed, not the day of the run (BillingInvoiceDate).
                invoiceDate = BillingInvoiceDate.forMonth(billingMonth, DocumentTime.now().toLocalDate()),
                partyId = freighaiCustomerId,
                currencyId = aedCurrencyId,
                referenceNo = referenceNo,
                narration = narration,
                lineItems = sliceContext.toFreighAiLineItems()
            )
            when (val result = freighAiInvoiceClient.createInvoice(request, authToken)) {
                is InvoiceCreationResult.Success -> {
                    freighaiInvoiceId = result.invoice.invoiceId
                    freighaiInvoiceNo = result.invoice.invoiceNo
                    freighaiVoucherId = result.invoice.voucherId
                    freighaiStatusAtSubmit = result.invoice.currentStatus ?: "DRAFT"
                    freighaiInvoiceDateAtSubmit = result.invoice.invoiceDate
                    freighaiDueDateAtSubmit = result.invoice.dueDate
                    freighaiOutstandingAtSubmit = result.invoice.outstandingAmount
                }
                is InvoiceCreationResult.Failure -> {
                    cascadeClient.clearLocks(grnIds, ginIds, serviceLogIds, authToken)
                    invoiceRepository.save(draft.copy(
                        status = BillingInvoiceStatus.SUBMISSION_FAILED,
                        submissionAttempts = draft.submissionAttempts + SubmissionAttempt(
                            attemptedAt = Instant.now(),
                            success = false,
                            errorMessage = "FreighAi create rejected: ${result.errorMessage}"
                        )
                    ))
                    throw IllegalStateException("FreighAi create rejected: ${result.errorMessage}")
                }
            }
        }

        val saved = invoiceRepository.save(
            draft.copy(
                status = BillingInvoiceStatus.SUBMITTED,
                freighaiInvoiceId = freighaiInvoiceId,
                freighaiInvoiceNo = freighaiInvoiceNo,
                freighaiVoucherId = freighaiVoucherId,
                freighaiStatus = freighaiStatusAtSubmit,
                freighaiInvoiceDate = freighaiInvoiceDateAtSubmit,
                freighaiDueDate = freighaiDueDateAtSubmit,
                freighaiOutstandingAmount = freighaiOutstandingAtSubmit,
                lastSyncedAt = Instant.now(),
                submissionAttempts = draft.submissionAttempts + SubmissionAttempt(
                    attemptedAt = Instant.now(),
                    success = true,
                    errorMessage = null
                )
            )
        )
        logger.info(
            "BillingRun SUBMITTED: customerId={} project={} month={} → freighaiInvoiceNo={} grandTotal={}",
            customerId, projectCode ?: "default", billingMonth, saved.freighaiInvoiceNo, saved.grandTotal
        )

        try {
            writeCostSnapshots(saved.billingInvoiceId, customerId, billingMonth, sliceContext)
        } catch (e: Exception) {
            logger.error("Cost snapshot write failed for invoice {} — continuing", saved.billingInvoiceId, e)
        }

        return saved
    }

    // ──────────────────────────────────────────────────────────────────
    // Cancel
    // ──────────────────────────────────────────────────────────────────

    @Transactional
    fun cancel(
        billingInvoiceId: String,
        reason: String,
        userEmail: String,
        authToken: String
    ): WmsBillingInvoice {
        val invoice = invoiceRepository.findById(billingInvoiceId).orElseThrow {
            IllegalArgumentException("WmsBillingInvoice '$billingInvoiceId' not found")
        }
        if (invoice.generationContractVersion == "WAREHOUSE_JOB_V1") {
            throw IllegalStateException(
                "WAREHOUSE_JOB_V1 cancellation must use the Warehouse Job recovery workflow; legacy snapshot deletion is forbidden"
            )
        }
        if (invoice.status == BillingInvoiceStatus.CANCELLED) return invoice

        // Cancel in FreighAi first if a binding exists.
        //
        // This must succeed before anything local is touched. FreighAi only
        // permits cancelling a DRAFT invoice — for SENT/PAID it answers 409 and
        // says to raise a credit note. Previously that refusal was logged and
        // ignored, so WMS would mark the invoice CANCELLED and release its
        // GRNs/GINs/ServiceLogs while FreighAi still held a live invoice with a
        // posted voucher. The freed records were then picked up by the next
        // billing run and the customer was invoiced twice for the same work.
        if (invoice.freighaiInvoiceId != null) {
            when (val result = freighAiInvoiceClient.cancelInvoice(invoice.freighaiInvoiceId, reason, authToken)) {
                is CancelResult.Success -> logger.info(
                    "FreighAi invoice {} cancelled; proceeding with local cascade", invoice.freighaiInvoiceId
                )
                is CancelResult.Rejected -> {
                    // Already cancelled on their side is fine — the local cleanup
                    // below is exactly what's still outstanding.
                    val alreadyCancelled = result.errorMessage.contains("already cancelled", ignoreCase = true)
                    if (!alreadyCancelled) {
                        throw IllegalStateException(
                            "FreighAi will not cancel invoice ${invoice.freighaiInvoiceNo ?: invoice.freighaiInvoiceId}: " +
                                "${result.errorMessage}. The WMS invoice was left untouched — cancelling it here " +
                                "would release its GRNs/GINs for re-billing while the customer still holds a live " +
                                "invoice. Raise a credit note in FreighAi instead."
                        )
                    }
                    logger.info(
                        "FreighAi invoice {} was already cancelled; continuing with local cleanup",
                        invoice.freighaiInvoiceId
                    )
                }
                is CancelResult.Unreachable -> throw IllegalStateException(
                    "Could not reach FreighAi to cancel invoice " +
                        "${invoice.freighaiInvoiceNo ?: invoice.freighaiInvoiceId} (${result.errorMessage}). " +
                        "Nothing was changed — try again once FreighAi is reachable."
                )
            }
        }

        // Clear locks across all source records.
        val grnIds = invoice.movementLines.filter { it.direction == MovementDirection.INBOUND }
            .flatMap { it.sourceRecordIds }.distinct()
        val ginIds = invoice.movementLines.filter { it.direction == MovementDirection.OUTBOUND }
            .flatMap { it.sourceRecordIds }.distinct()
        val serviceLogIds = invoice.serviceLines.flatMap { it.serviceLogIds }.distinct()

        // Phase B: delete cost snapshots tied to this invoice. Snapshots are
        // immutable historical records, so cancelling the invoice is the only
        // path that removes them. Done before cascade clear-lock so a partial
        // failure leaves the system in a recoverable state (invoice still
        // CANCELLED, locks cleared, only stale snapshots remain).
        try {
            val deleted = costSnapshotRepository.deleteByBillingInvoiceId(billingInvoiceId)
            if (deleted > 0) {
                logger.info("Deleted {} cost snapshots tied to cancelled invoice {}", deleted, billingInvoiceId)
            }
        } catch (e: Exception) {
            logger.error("Cost snapshot delete failed for cancelled invoice {} — continuing", billingInvoiceId, e)
        }

        // Phase C: release MovementCostAdjustment locks (set billingInvoiceId
        // back to null) so admins can edit/delete the adjustments again now
        // that they're no longer attached to a SUBMITTED invoice.
        try {
            movementCostAdjustmentService.unlockFromBillingInvoice(billingInvoiceId)
        } catch (e: Exception) {
            logger.error("Movement cost adjustment unlock failed for cancelled invoice {} — continuing", billingInvoiceId, e)
        }

        val outcome = cascadeClient.clearLocks(grnIds, ginIds, serviceLogIds, authToken)
        if (!outcome.isAllSuccess()) {
            logger.warn(
                "Cascade clear-lock for cancel of {} had failures: {} — manual cleanup may be needed.",
                billingInvoiceId, outcome.summary()
            )
        }

        return invoiceRepository.save(
            invoice.copy(
                status = BillingInvoiceStatus.CANCELLED,
                cancelledAt = Instant.now(),
                cancelledBy = userEmail,
                cancelReason = reason
            )
        )
    }

    // ──────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────

    /**
     * Build the lines + warnings for a (customer, month): one context per warehouse when the
     * customer is invoiced per warehouse, otherwise exactly one. Shared between preview and
     * generate so the math is identical. Each context becomes that warehouse's invoice(s) - one
     * per project bucket, as before.
     *
     * [countingRulesOverride] is for side-by-side comparisons in preview only; generate always
     * uses the rules the billing month calls for.
     */
    private fun buildContexts(
        customerId: Long,
        billingMonth: YearMonth,
        authToken: String,
        countingRulesOverride: CountingRules? = null
    ): List<BillingContext>? {
        val profile = billingProfileRepository.findById(customerId).orElse(null) ?: return null
        if (!profile.billingEnabled) {
            return listOf(BillingContext(
                profile = profile,
                storageLines = emptyList(),
                movementLines = emptyList(),
                serviceLines = emptyList(),
                subtotal = BigDecimal.ZERO,
                totalVat = BigDecimal.ZERO,
                grandTotal = BigDecimal.ZERO,
                minimumChargeApplied = null,
                warnings = listOf(DataQualityWarning(
                    severity = WarningSeverity.BLOCKER,
                    code = "BILLING_DISABLED",
                    message = "Billing is disabled for customer $customerId. Enable it on the Billing tab first."
                ))
            ))
        }

        val warnings = mutableListOf<DataQualityWarning>()

        // Phase A: tenant-level defaults sit at the bottom of the rate +
        // ChargeType-binding cascade. Loaded once per run; null = "admin
        // hasn't configured tenant defaults yet" → cascade simply skips.
        val tenantDefaults: TenantBillingDefaults? = tenantBillingDefaultsService.findOrNull()
        // Phase B: tenant-level cost defaults for the cost-side ladder.
        // Snapshotted into BillingContext so writeCostSnapshots() uses the
        // exact value that was active when the line totals were computed.
        val tenantCosts: TenantOperationalCosts? = tenantOperationalCostsService.findOrNull()

        // Resolve effective ChargeType IDs via cascade (customer profile
        // first, fall back to tenant default).
        val storageChargeTypeId =
            profile.freighaiStorageChargeTypeId ?: tenantDefaults?.freighaiStorageChargeTypeId
        val inboundChargeTypeId =
            profile.freighaiInboundMovementChargeTypeId ?: tenantDefaults?.freighaiInboundMovementChargeTypeId
        val outboundChargeTypeId =
            profile.freighaiOutboundMovementChargeTypeId ?: tenantDefaults?.freighaiOutboundMovementChargeTypeId

        // Audit fix (Finding 12): batch-fetch all FreighAi ChargeTypes once,
        // index by id, then look up locally. Replaces the previous per-call
        // pattern (3 fixed + 1 per service-subscription = N+3 calls) with a
        // single round-trip.
        val chargeTypeIndex = freighAiChargeTypeClient.listChargeTypes(authToken, activeOnly = false)
            .associateBy { it.chargeTypeId }
        val storageCt = storageChargeTypeId?.let { chargeTypeIndex[it] }
        val inboundCt = inboundChargeTypeId?.let { chargeTypeIndex[it] }
        val outboundCt = outboundChargeTypeId?.let { chargeTypeIndex[it] }
        if (storageCt == null) warnings += DataQualityWarning(
            severity = WarningSeverity.BLOCKER,
            code = "STORAGE_CHARGE_TYPE_MISSING",
            message = if (storageChargeTypeId.isNullOrBlank())
                "No storage FreighAi ChargeType configured. Set it on the customer Billing tab or in Settings → Billing → Tenant Defaults."
            else
                "Storage ChargeType '$storageChargeTypeId' not found in FreighAi"
        )
        if (inboundCt == null) warnings += DataQualityWarning(
            severity = WarningSeverity.BLOCKER,
            code = "INBOUND_CHARGE_TYPE_MISSING",
            message = if (inboundChargeTypeId.isNullOrBlank())
                "No inbound movement FreighAi ChargeType configured. Set it on the customer Billing tab or in Settings → Billing → Tenant Defaults."
            else
                "Inbound ChargeType '$inboundChargeTypeId' not found in FreighAi"
        )
        if (outboundCt == null) warnings += DataQualityWarning(
            severity = WarningSeverity.BLOCKER,
            code = "OUTBOUND_CHARGE_TYPE_MISSING",
            message = if (outboundChargeTypeId.isNullOrBlank())
                "No outbound movement FreighAi ChargeType configured. Set it on the customer Billing tab or in Settings → Billing → Tenant Defaults."
            else
                "Outbound ChargeType '$outboundChargeTypeId' not found in FreighAi"
        )

        val split = profile.invoicePerWarehouse
        val rules = countingRulesOverride ?: CountingRules.forMonth(billingMonth, YearMonth.parse(palletWiseCountingFrom))
        val warehouseNames = if (split) warehouseAttribution.warehouseNames() else emptyMap()

        // Each aggregator runs once; per-warehouse results are keyed by warehouse id, and by the
        // null key alone when the customer is invoiced as one.
        val occupancy = occupancyAggregator.aggregate(customerId, billingMonth, rules, split)
        val inbound = if (inboundCt != null && inboundChargeTypeId != null) {
            movementAggregator.aggregateInbound(customerId, billingMonth, split)
        } else emptyMap()
        val outbound = if (outboundCt != null && outboundChargeTypeId != null) {
            movementAggregator.aggregateOutbound(customerId, billingMonth, split)
        } else emptyMap()
        val services = serviceLogAggregator.aggregate(customerId, billingMonth, split)
        val expenses = expensesByWarehouse(supplierExpenses.forMonth(customerId, billingMonth.toString()), split, warehouseNames.keys)
        // Phase B: lift catalogByCode out of the conditional so cost
        // snapshots can use it after lines are built. Empty when no logs.
        val catalogByCode: Map<String, ServiceCatalog> = if (services.isNotEmpty()) {
            catalogRepository.findAll().associateBy { it.serviceCode }
        } else emptyMap()

        // A warehouse gets an invoice for any activity there, or for a minimum configured on it.
        val warehouses: List<String?> = if (!split) listOf(null) else {
            (occupancy.keys + inbound.keys + outbound.keys + services.keys + expenses.keys +
                profile.warehouseRates.filter { it.monthlyMinimum != null }.map { it.warehouseId })
                .distinct()
                .sortedWith(compareBy(nullsLast()) { it })
                .ifEmpty { listOf(null) }
        }

        val setup = BillingSetup(
            profile = profile,
            billingMonth = billingMonth,
            rules = rules,
            invoicePerWarehouse = split,
            tenantDefaults = tenantDefaults,
            tenantCosts = tenantCosts,
            chargeTypeIndex = chargeTypeIndex,
            storageChargeTypeId = storageChargeTypeId,
            storageCt = storageCt,
            inboundChargeTypeId = inboundChargeTypeId,
            inboundCt = inboundCt,
            outboundChargeTypeId = outboundChargeTypeId,
            outboundCt = outboundCt,
            catalogByCode = catalogByCode,
            warnings = warnings
        )
        return warehouses.map { warehouseId ->
            buildWarehouseContext(
                setup = setup,
                warehouseId = warehouseId,
                // A warehouse id in a bin code that no longer has a warehouse record still prints.
                warehouseName = warehouseId?.let { warehouseNames[it] ?: it },
                occupancy = occupancy[warehouseId],
                inbound = inbound[warehouseId],
                outbound = outbound[warehouseId],
                aggregated = services[warehouseId].orEmpty(),
                expenses = expenses[warehouseId].orEmpty()
            )
        }
    }

    /**
     * Supplier expenses follow the warehouse of the GRN or GIN they are attached to when the
     * customer is invoiced per warehouse; a monthly cost follows the warehouse it names.
     */
    private fun expensesByWarehouse(
        expenses: List<com.wmspro.tenant.billing.adjustment.SupplierExpense>,
        split: Boolean,
        warehouseIds: Set<String>
    ): Map<String?, List<com.wmspro.tenant.billing.adjustment.SupplierExpense>> {
        if (!split) return mapOf(null to expenses)
        if (expenses.isEmpty()) return emptyMap()
        val linkedTo = { type: com.wmspro.tenant.billing.adjustment.AdjustmentAttachedType ->
            expenses.mapNotNull { e -> e.attachedTo?.takeIf { e.warehouseId == null && it.type == type }?.id }
        }
        val receiptWarehouses = warehouseAttribution.receivingRecordWarehouses(linkedTo(com.wmspro.tenant.billing.adjustment.AdjustmentAttachedType.GRN))
        val shipmentWarehouses = warehouseAttribution.fulfillmentWarehouses(linkedTo(com.wmspro.tenant.billing.adjustment.AdjustmentAttachedType.GIN), warehouseIds)
        return expenses.groupBy { e ->
            val link = e.attachedTo
            e.warehouseId ?: when (link?.type) {
                com.wmspro.tenant.billing.adjustment.AdjustmentAttachedType.GRN -> receiptWarehouses[link.id]
                com.wmspro.tenant.billing.adjustment.AdjustmentAttachedType.GIN -> shipmentWarehouses[link.id]
                null -> null
            }
        }
    }

    /** Lines, minimum and totals for one warehouse (or the whole customer, when not split). */
    private fun buildWarehouseContext(
        setup: BillingSetup,
        warehouseId: String?,
        warehouseName: String?,
        occupancy: OccupancyResult?,
        inbound: InboundMovementResult?,
        outbound: OutboundMovementResult?,
        aggregated: Map<com.wmspro.tenant.billing.invoice.aggregator.ServiceLineKey, AggregatedServiceLine>,
        expenses: List<com.wmspro.tenant.billing.adjustment.SupplierExpense>
    ): BillingContext {
        val profile = setup.profile
        val billingMonth = setup.billingMonth
        val tenantDefaults = setup.tenantDefaults
        val storageCt = setup.storageCt
        val storageChargeTypeId = setup.storageChargeTypeId
        val warnings = setup.warnings.toMutableList()
        val warehouseRate = if (setup.invoicePerWarehouse) {
            profile.warehouseRates.firstOrNull { it.warehouseId == warehouseId }
        } else null
        // Split invoices say which warehouse they are for on every line: the FreighAi Warehouse
        // Job carries no warehouse field the customer would see.
        fun describe(label: String) = listOfNotNull(label, formatMonth(billingMonth), warehouseName).joinToString(" – ")

        // ── Storage lines ────────────────────────────────────────────
        val storageLines = mutableListOf<StorageLine>()
        var storageSubtotal = BigDecimal.ZERO
        if (storageCt != null && storageChargeTypeId != null && occupancy != null) {
            for ((projectCode, cbmDays) in occupancy.cbmDaysByProject) {
                if (cbmDays.signum() == 0) continue
                val (rate, projectLabel) = resolveStorageRate(profile, projectCode, tenantDefaults, warehouseRate)
                if (rate == null || rate.signum() == 0) {
                    warnings += DataQualityWarning(
                        severity = WarningSeverity.WARNING,
                        code = if (rate == null) "STORAGE_RATE_MISSING" else "STORAGE_RATE_ZERO",
                        message = if (rate == null)
                            "No storage rate resolved for project '${projectCode ?: "Unassigned"}' — set on profile or tenant defaults — line skipped"
                        else
                            "Storage rate for project '${projectCode ?: "Unassigned"}' is 0 — line skipped",
                        affectedIds = listOf(projectCode ?: "_default_")
                    )
                    continue
                }
                val amount = cbmDays.multiply(rate).setScale(2, RoundingMode.HALF_UP)
                val vatAmt = amount.multiply(storageCt.vatPercent).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
                storageLines += StorageLine(
                    projectCode = projectCode,
                    projectLabel = projectLabel,
                    cbmDays = cbmDays,
                    ratePerDay = rate,
                    amount = amount,
                    vatPercent = storageCt.vatPercent,
                    vatAmount = vatAmt,
                    // Phase G: drop project from line description — the invoice
                    // header carries the project. Use the FreighAi ChargeType
                    // label as the prefix so admin-side label edits propagate.
                    description = describe(storageCt.label),
                    freighaiChargeTypeId = storageChargeTypeId,
                    warehouseId = warehouseId,
                    warehouseName = warehouseName
                )
                storageSubtotal = storageSubtotal.add(amount)
            }
        }
        // Phase H: apply storage minimum by collapsing into a single
        // bumped-quantity line on the default bucket (projectCode=null) —
        // no separate "top-up" line. We inflate the quantity (not the
        // rate) so the customer-visible rate matches the contracted sheet.
        // The audit trail lives on `WmsBillingInvoice.minimumChargeApplied`,
        // surfaced only on the WMS admin breakdown surface.
        //
        // Invoiced per warehouse, each warehouse has its own minimum and the customer-level one
        // does not apply: it would otherwise be charged once per warehouse.
        val effectiveMinimum = if (setup.invoicePerWarehouse) {
            warehouseRate?.monthlyMinimum
        } else {
            profile.defaultMonthlyMinimum ?: tenantDefaults?.defaultMonthlyMinimum
        }
        var minimumApplied: BigDecimal? = null
        if (effectiveMinimum != null
            && storageSubtotal < effectiveMinimum
            && storageCt != null
            && storageChargeTypeId != null) {
            val gap = effectiveMinimum.subtract(storageSubtotal).setScale(2, RoundingMode.HALF_UP)
            if (gap.signum() > 0) {
                val (defaultRate, defaultLabel) = resolveStorageRate(profile, null, tenantDefaults, warehouseRate)
                val effectiveDefaultRate = defaultRate ?: BigDecimal.ZERO
                val defaultIdx = storageLines.indexOfFirst { it.projectCode == null }
                val newVat = gap.multiply(storageCt.vatPercent).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
                if (defaultIdx >= 0) {
                    // Existing default-bucket activity — bump its quantity so the
                    // customer-visible rate stays at the contracted value.
                    val existing = storageLines[defaultIdx]
                    val newAmount = existing.amount.add(gap).setScale(2, RoundingMode.HALF_UP)
                    val newQty = newAmount.divide(existing.ratePerDay, 2, RoundingMode.HALF_UP)
                    val bumpedVat = newAmount.multiply(storageCt.vatPercent).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
                    storageLines[defaultIdx] = existing.copy(
                        cbmDays = newQty,
                        amount = newAmount,
                        vatAmount = bumpedVat
                    )
                } else if (effectiveDefaultRate.signum() > 0) {
                    // No default-bucket activity but a per-CBM-d rate is configured —
                    // emit a single bumped-Qty line so Qty × Rate = Amount holds.
                    val newQty = gap.divide(effectiveDefaultRate, 2, RoundingMode.HALF_UP)
                    storageLines += StorageLine(
                        projectCode = null,
                        projectLabel = defaultLabel,
                        cbmDays = newQty,
                        ratePerDay = effectiveDefaultRate,
                        amount = gap,
                        vatPercent = storageCt.vatPercent,
                        vatAmount = newVat,
                        description = describe(storageCt.label),
                        freighaiChargeTypeId = storageChargeTypeId,
                        warehouseId = warehouseId,
                        warehouseName = warehouseName
                    )
                } else {
                    // Pure flat-fee customer — no real storage and no per-CBM-d
                    // rate configured. Emit a single line carrying just the
                    // minimum amount; toFreighAiLineItems re-shapes this to
                    // 1 month × amount on the FreighAi boundary so the math
                    // ties out for the customer-facing PDF. Description is
                    // unified with the other branches so flat-fee invoices
                    // are visually indistinguishable from rate-based ones.
                    storageLines += StorageLine(
                        projectCode = null,
                        projectLabel = defaultLabel,
                        cbmDays = BigDecimal.ZERO,
                        ratePerDay = BigDecimal.ZERO,
                        amount = gap,
                        vatPercent = storageCt.vatPercent,
                        vatAmount = newVat,
                        description = describe(storageCt.label),
                        freighaiChargeTypeId = storageChargeTypeId,
                        warehouseId = warehouseId,
                        warehouseName = warehouseName
                    )
                }
                minimumApplied = gap
                storageSubtotal = storageSubtotal.add(gap)
            }
        }
        for (w in occupancy?.warnings.orEmpty()) {
            warnings += DataQualityWarning(
                severity = WarningSeverity.WARNING,
                code = w.code,
                message = "Item ${w.affectedId} contributed 0 CBM (missing dimensions)",
                affectedIds = listOf(w.affectedId)
            )
        }

        // ── Movement lines ───────────────────────────────────────────
        val movementLines = mutableListOf<MovementLine>()
        val inboundCt = setup.inboundCt
        val inboundChargeTypeId = setup.inboundChargeTypeId
        if (inboundCt != null && inboundChargeTypeId != null && inbound != null) {
            for ((projectCode, bucket) in inbound.byProject) {
                val (rate, projectLabel) = resolveInboundRate(profile, projectCode, tenantDefaults, warehouseRate)
                if (rate == null || rate.signum() == 0) continue  // null rate = no inbound charge
                val amount = bucket.totalCbm.multiply(rate).setScale(2, RoundingMode.HALF_UP)
                val vatAmt = amount.multiply(inboundCt.vatPercent).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
                movementLines += MovementLine(
                    direction = MovementDirection.INBOUND,
                    projectCode = projectCode,
                    projectLabel = projectLabel,
                    totalCbm = bucket.totalCbm,
                    ratePerCbm = rate,
                    amount = amount,
                    vatPercent = inboundCt.vatPercent,
                    vatAmount = vatAmt,
                    // Phase G: ChargeType label as prefix.
                    description = describe(inboundCt.label),
                    freighaiChargeTypeId = inboundChargeTypeId,
                    sourceRecordIds = bucket.sourceRecordIds.toList(),
                    warehouseId = warehouseId,
                    warehouseName = warehouseName
                )
            }
            for (w in inbound.warnings) warnings += DataQualityWarning(
                severity = WarningSeverity.WARNING,
                code = w.code,
                message = "Inbound record ${w.recordId} had partial dimensions",
                affectedIds = listOf(w.recordId)
            )
        }
        val outboundCt = setup.outboundCt
        val outboundChargeTypeId = setup.outboundChargeTypeId
        if (outboundCt != null && outboundChargeTypeId != null && outbound != null) {
            for ((projectCode, bucket) in outbound.byProject) {
                val (rate, projectLabel) = resolveOutboundRate(profile, projectCode, tenantDefaults, warehouseRate)
                if (rate == null || rate.signum() == 0) continue
                val amount = bucket.totalCbm.multiply(rate).setScale(2, RoundingMode.HALF_UP)
                val vatAmt = amount.multiply(outboundCt.vatPercent).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
                movementLines += MovementLine(
                    direction = MovementDirection.OUTBOUND,
                    projectCode = projectCode,
                    projectLabel = projectLabel,
                    totalCbm = bucket.totalCbm,
                    ratePerCbm = rate,
                    amount = amount,
                    vatPercent = outboundCt.vatPercent,
                    vatAmount = vatAmt,
                    // Phase G: ChargeType label as prefix.
                    description = describe(outboundCt.label),
                    freighaiChargeTypeId = outboundChargeTypeId,
                    sourceRecordIds = bucket.sourceRecordIds.toList(),
                    warehouseId = warehouseId,
                    warehouseName = warehouseName
                )
            }
            for (w in outbound.warnings) warnings += DataQualityWarning(
                severity = WarningSeverity.WARNING,
                code = w.code,
                message = "Outbound record ${w.recordId} had partial dimensions",
                affectedIds = listOf(w.recordId)
            )
        }

        // ── Service lines ────────────────────────────────────────────
        val serviceLines = mutableListOf<ServiceLine>()
        // Phase G: aggregator now keys by (serviceCode, projectCode) so
        // each per-project invoice slices to its own service lines.
        for ((key, agg) in aggregated) {
            val serviceCode = key.serviceCode
            val projectCode = key.projectCode
            val sub = profile.serviceSubscriptions.firstOrNull { it.serviceCode == serviceCode }
            val cat = setup.catalogByCode[serviceCode]
            if (sub == null || !sub.isActive) {
                warnings += DataQualityWarning(
                    severity = WarningSeverity.WARNING,
                    code = "SERVICE_NOT_SUBSCRIBED",
                    message = "Service '$serviceCode' has logs but no active subscription on the customer's profile",
                    affectedIds = agg.serviceLogIds
                )
                continue
            }
            if (cat == null) {
                warnings += DataQualityWarning(
                    severity = WarningSeverity.BLOCKER,
                    code = "SERVICE_CATALOG_MISSING",
                    message = "Service '$serviceCode' has logs but no catalog entry exists",
                    affectedIds = agg.serviceLogIds
                )
                continue
            }
            // Cascade rate when a log has no per-entry override.
            val cascadeRate = sub.customRatePerUnit ?: cat.standardRatePerUnit
            // Sum subtotal honoring each log's own customRatePerUnit when set;
            // logs without override fall back to the cascade rate. Rounding to
            // 2dp here so the invoice's totals are the cents-truthful sum.
            val amount = agg.entries.fold(BigDecimal.ZERO) { acc, entry ->
                val effRate = entry.customRatePerUnit ?: cascadeRate
                acc.add(entry.quantity.multiply(effRate))
            }.setScale(2, RoundingMode.HALF_UP)
            // Blended rate so the invoice line still reads as qty × rate ≈ amount.
            // If all entries shared one rate, blendedRate equals it exactly.
            val blendedRate = if (agg.totalQuantity > BigDecimal.ZERO) {
                amount.divide(agg.totalQuantity, 2, RoundingMode.HALF_UP)
            } else BigDecimal.ZERO
            // Use the prefetched chargeTypeIndex (Finding 12 fix) to avoid an N+1 round-trip per service.
            val ctForVat = setup.chargeTypeIndex[cat.freighaiChargeTypeId]
            val effectiveVat = cat.vatPercent ?: ctForVat?.vatPercent ?: BigDecimal.ZERO
            val vatAmt = amount.multiply(effectiveVat).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
            serviceLines += ServiceLine(
                serviceCode = serviceCode,
                serviceLabel = cat.label,
                unit = cat.unit,
                quantity = agg.totalQuantity,
                ratePerUnit = blendedRate,
                amount = amount,
                vatPercent = effectiveVat,
                vatAmount = vatAmt,
                description = describe(cat.label),
                freighaiChargeTypeId = cat.freighaiChargeTypeId,
                serviceLogIds = agg.serviceLogIds,
                projectCode = projectCode,
                warehouseId = warehouseId,
                warehouseName = warehouseName
            )
        }

        // ── Totals ───────────────────────────────────────────────────
        val subtotalAll = (storageLines.sumOf { it.amount }
            + movementLines.sumOf { it.amount }
            + serviceLines.sumOf { it.amount }).setScale(2, RoundingMode.HALF_UP)
        val totalVat = (storageLines.sumOf { it.vatAmount }
            + movementLines.sumOf { it.vatAmount }
            + serviceLines.sumOf { it.vatAmount }).setScale(2, RoundingMode.HALF_UP)
        val grandTotal = subtotalAll.add(totalVat).setScale(2, RoundingMode.HALF_UP)

        return BillingContext(
            profile = profile,
            storageLines = storageLines,
            movementLines = movementLines,
            serviceLines = serviceLines,
            subtotal = subtotalAll,
            totalVat = totalVat,
            grandTotal = grandTotal,
            minimumChargeApplied = minimumApplied,
            warnings = warnings,
            occupancyResult = occupancy,
            inboundResult = inbound,
            outboundResult = outbound,
            serviceAggregated = aggregated,
            catalogByCode = setup.catalogByCode,
            supplierExpenses = expenses,
            tenantCostDefaults = setup.tenantCosts,
            warehouseId = warehouseId,
            warehouseName = warehouseName,
            countingRules = setup.rules
        )
    }

    // ──────────────────────────────────────────────────────────────────
    // Phase B: cost snapshot writer
    // ──────────────────────────────────────────────────────────────────

    /**
     * Writes one [BillingRunCostSnapshot] per source record (GRN, GIN,
     * ServiceLog) plus one per storage line (project bucket) into the
     * `billing_run_cost_snapshot` collection. The snapshots are immutable
     * once written and are only deleted when the parent invoice is
     * cancelled.
     *
     * Granularity rationale:
     *   - Storage: one snapshot per (project) bucket. Per-storage-item
     *     granularity would explode for large customers (e.g. 8000+ items)
     *     with no audit value beyond what the bucket already provides.
     *   - Movement: one snapshot per source GRN/GIN. Per-shipment cost
     *     adjustments (Phase C) attach to specific GRNs/GINs, so this is
     *     the natural granularity.
     *   - Service: one snapshot per ServiceLog. Per-log cost overrides
     *     (Phase C) attach to specific logs, so per-log is required.
     *
     * Phase B writes empty `adjustments` lists. Phase C extends both
     * movement and service paths to include real adjustments.
     */
    private fun writeCostSnapshots(
        billingInvoiceId: String,
        customerId: Long,
        billingMonth: String,
        context: BillingContext
    ) {
        val prepared = buildCostSnapshots(billingInvoiceId, customerId, billingMonth, context)
        if (prepared.snapshots.isNotEmpty()) {
            costSnapshotRepository.saveAll(prepared.snapshots)
            logger.info("Cost snapshots: wrote {} for invoice {}", prepared.snapshots.size, billingInvoiceId)
        }
        if (prepared.adjustmentIds.isNotEmpty()) {
            movementCostAdjustmentService.lockToBillingInvoice(prepared.adjustmentIds, billingInvoiceId)
        }
    }

    private fun buildCostSnapshots(
        billingInvoiceId: String,
        customerId: Long,
        billingMonth: String,
        context: BillingContext
    ): PreparedCostSnapshots {
        val tenantCosts = context.tenantCostDefaults
        val storageBaseCost = tenantCosts?.baseStorageCostPerCbmDay
        val inboundBaseCost = tenantCosts?.baseInboundCostPerCbm
        val outboundBaseCost = tenantCosts?.baseOutboundCostPerCbm

        val snapshots = mutableListOf<BillingRunCostSnapshot>()

        // Storage — one per StorageLine.
        for (line in context.storageLines) {
            val totalCost = storageBaseCost?.let { line.cbmDays.multiply(it).setScale(2, RoundingMode.HALF_UP) }
            val margin = totalCost?.let { line.amount.subtract(it).setScale(2, RoundingMode.HALF_UP) }
            snapshots += BillingRunCostSnapshot(
                snapshotId = newSnapshotId(),
                billingInvoiceId = billingInvoiceId,
                customerId = customerId,
                billingMonth = billingMonth,
                sourceType = SnapshotSourceType.STORAGE,
                sourceRecord = SnapshotRef(
                    type = SnapshotSourceType.STORAGE,
                    id = "$billingInvoiceId-storage-${line.projectCode ?: "_unassigned_"}",
                    number = line.projectLabel ?: "Unassigned"
                ),
                projectCode = line.projectCode,
                quantity = line.cbmDays,
                unit = "CBM-day",
                baseCostRate = storageBaseCost,
                adjustments = emptyList(),
                effectiveCostRate = storageBaseCost,
                totalCost = totalCost,
                revenueRate = line.ratePerDay,
                revenueAmount = line.amount,
                margin = margin,
                costTreatment = tenantCosts?.storageCostTreatment ?: "INTERNAL_STANDARD",
                freighaiChargeTypeId = line.freighaiChargeTypeId
            )
        }

        // Movement — one snapshot per source GRN/GIN. The bucket's `records`
        // list carries per-shipment CBM that the line builder used to produce
        // the bucket totals. Phase C: pull MovementCostAdjustment entries per
        // record and fold their delta into the effective cost rate.
        val adjustmentsToLock = mutableListOf<String>()
        for (line in context.movementLines) {
            val baseCost = if (line.direction == MovementDirection.INBOUND) inboundBaseCost else outboundBaseCost
            val sourceType = if (line.direction == MovementDirection.INBOUND)
                SnapshotSourceType.INBOUND else SnapshotSourceType.OUTBOUND
            val records = when (line.direction) {
                MovementDirection.INBOUND -> context.inboundResult?.byProject?.get(line.projectCode)?.records
                MovementDirection.OUTBOUND -> context.outboundResult?.byProject?.get(line.projectCode)?.records
            } ?: emptyList()
            for (rec in records) {
                val recAdjustments = movementCostAdjustmentService.findUnbilledForRecord(rec.recordId)
                val deltaSum = recAdjustments.fold(BigDecimal.ZERO) { acc, a -> acc.add(a.ratePerUnitDelta) }
                val effectiveCostRate = baseCost?.add(deltaSum)
                val totalCost = effectiveCostRate?.let { rec.cbm.multiply(it).setScale(2, RoundingMode.HALF_UP) }
                val revenueAmount = rec.cbm.multiply(line.ratePerCbm).setScale(2, RoundingMode.HALF_UP)
                val margin = totalCost?.let { revenueAmount.subtract(it).setScale(2, RoundingMode.HALF_UP) }
                snapshots += BillingRunCostSnapshot(
                    snapshotId = newSnapshotId(),
                    billingInvoiceId = billingInvoiceId,
                    customerId = customerId,
                    billingMonth = billingMonth,
                    sourceType = sourceType,
                    sourceRecord = SnapshotRef(
                        type = sourceType,
                        id = rec.recordId,
                        number = rec.recordNumber
                    ),
                    projectCode = rec.projectCode,
                    quantity = rec.cbm,
                    unit = "CBM",
                    baseCostRate = baseCost,
                    adjustments = recAdjustments.map { a ->
                        CostAdjustmentSnapshot(
                            sourceAdjustmentId = a.adjustmentId,
                            reason = a.reason,
                            ratePerUnitDelta = a.ratePerUnitDelta,
                            notes = a.notes
                        )
                    },
                    effectiveCostRate = effectiveCostRate,
                    totalCost = totalCost,
                    revenueRate = line.ratePerCbm,
                    revenueAmount = revenueAmount,
                    margin = margin,
                    costTreatment = when (line.direction) {
                        MovementDirection.INBOUND -> tenantCosts?.inboundCostTreatment
                        MovementDirection.OUTBOUND -> tenantCosts?.outboundCostTreatment
                    } ?: "INTERNAL_STANDARD",
                    freighaiChargeTypeId = line.freighaiChargeTypeId
                )
                adjustmentsToLock += recAdjustments.map { it.adjustmentId }
            }
        }

        // Service — one snapshot per ServiceLog within each ServiceLine.
        for (line in context.serviceLines) {
            // Phase G: aggregator keyed by (serviceCode, projectCode).
            val agg = context.serviceAggregated[
                com.wmspro.tenant.billing.invoice.aggregator.ServiceLineKey(line.serviceCode, line.projectCode)
            ] ?: continue
            val cat = context.catalogByCode[line.serviceCode] ?: continue
            val baseCost = cat.standardCostPerUnit
            val sub = context.profile.serviceSubscriptions.firstOrNull { it.serviceCode == line.serviceCode }
            for (entry in agg.entries) {
                // Phase C cascade: log override → catalog standard cost.
                val effectiveCost = entry.customCostPerUnit ?: baseCost
                val totalCost = effectiveCost?.let { entry.quantity.multiply(it).setScale(2, RoundingMode.HALF_UP) }
                // Per-log effective rate uses the cascade we already built into the
                // ServiceLogAggregator's per-entry shape (Phase 13).
                val perLogRate = entry.customRatePerUnit
                    ?: sub?.customRatePerUnit
                    ?: cat.standardRatePerUnit
                val revenueAmount = entry.quantity.multiply(perLogRate).setScale(2, RoundingMode.HALF_UP)
                val margin = totalCost?.let { revenueAmount.subtract(it).setScale(2, RoundingMode.HALF_UP) }
                snapshots += BillingRunCostSnapshot(
                    snapshotId = newSnapshotId(),
                    billingInvoiceId = billingInvoiceId,
                    customerId = customerId,
                    billingMonth = billingMonth,
                    sourceType = SnapshotSourceType.SERVICE,
                    sourceRecord = SnapshotRef(
                        type = SnapshotSourceType.SERVICE,
                        id = entry.serviceLogId,
                        number = null
                    ),
                    serviceCode = line.serviceCode,
                    projectCode = line.projectCode,
                    quantity = entry.quantity,
                    unit = cat.unit,
                    baseCostRate = baseCost,
                    adjustments = emptyList(),
                    effectiveCostRate = effectiveCost,
                    totalCost = totalCost,
                    revenueRate = perLogRate,
                    revenueAmount = revenueAmount,
                    margin = margin,
                    costTreatment = cat.costTreatment,
                    freighaiChargeTypeId = line.freighaiChargeTypeId
                )
            }
        }

        snapshots += context.supplierExpenses.map { it.snapshot(billingInvoiceId) }
        return PreparedCostSnapshots(snapshots, adjustmentsToLock.distinct())
    }

    private data class PreparedCostSnapshots(
        val snapshots: List<BillingRunCostSnapshot>,
        val adjustmentIds: List<String>
    )

    private fun newSnapshotId(): String =
        "costsnap_${UUID.randomUUID().toString().replace("-", "").take(16)}"

    private fun stableHash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Phase A cascade: project rate → warehouse rate → customer default → tenant default.
     * Each level is independently nullable; the first non-null wins. The warehouse rung only
     * exists for customers invoiced per warehouse. Returns null only if every rung is null.
     */
    private fun resolveStorageRate(
        profile: CustomerBillingProfile,
        projectCode: String?,
        tenantDefaults: TenantBillingDefaults?,
        warehouseRate: WarehouseRate?
    ): Pair<BigDecimal?, String?> {
        val project = if (projectCode != null) {
            profile.projects.firstOrNull { it.projectCode == projectCode && it.isActive }
        } else null
        val rate = project?.cbmRatePerDay
            ?: warehouseRate?.cbmRatePerDay
            ?: profile.defaultCbmRatePerDay
            ?: tenantDefaults?.defaultStorageRatePerCbmDay
        return rate to project?.label
    }

    private fun resolveInboundRate(
        profile: CustomerBillingProfile,
        projectCode: String?,
        tenantDefaults: TenantBillingDefaults?,
        warehouseRate: WarehouseRate?
    ): Pair<BigDecimal?, String?> {
        val project = if (projectCode != null) {
            profile.projects.firstOrNull { it.projectCode == projectCode && it.isActive }
        } else null
        val rate = project?.inboundCbmRate
            ?: warehouseRate?.inboundCbmRate
            ?: profile.defaultInboundCbmRate
            ?: tenantDefaults?.defaultInboundCbmRate
        return rate to project?.label
    }

    private fun resolveOutboundRate(
        profile: CustomerBillingProfile,
        projectCode: String?,
        tenantDefaults: TenantBillingDefaults?,
        warehouseRate: WarehouseRate?
    ): Pair<BigDecimal?, String?> {
        val project = if (projectCode != null) {
            profile.projects.firstOrNull { it.projectCode == projectCode && it.isActive }
        } else null
        val rate = project?.outboundCbmRate
            ?: warehouseRate?.outboundCbmRate
            ?: profile.defaultOutboundCbmRate
            ?: tenantDefaults?.defaultOutboundCbmRate
        return rate to project?.label
    }

    private fun formatMonth(ym: YearMonth): String =
        ym.format(DateTimeFormatter.ofPattern("MMMM yyyy"))

    private fun emptyPreview(
        customerId: Long,
        billingMonth: String,
        alreadyGenerated: Boolean,
        existingInvoiceId: String?,
        blocker: String
    ): BillingPreviewResponse = BillingPreviewResponse(
        customerId = customerId,
        billingMonth = billingMonth,
        storageLines = emptyList(),
        movementLines = emptyList(),
        serviceLines = emptyList(),
        subtotal = BigDecimal.ZERO,
        totalVat = BigDecimal.ZERO,
        grandTotal = BigDecimal.ZERO,
        minimumChargeApplied = null,
        dataQualityWarnings = listOf(
            DataQualityWarning(WarningSeverity.BLOCKER, "NO_PROFILE", blocker)
        ),
        canGenerate = false,
        alreadyGenerated = alreadyGenerated,
        existingInvoiceId = existingInvoiceId
    )
}

/** What every warehouse's context shares: the profile, rules, rates and charge types for the run. */
private data class BillingSetup(
    val profile: CustomerBillingProfile,
    val billingMonth: YearMonth,
    val rules: CountingRules,
    val invoicePerWarehouse: Boolean,
    val tenantDefaults: TenantBillingDefaults?,
    val tenantCosts: TenantOperationalCosts?,
    val chargeTypeIndex: Map<String, FreighAiChargeType>,
    val storageChargeTypeId: String?,
    val storageCt: FreighAiChargeType?,
    val inboundChargeTypeId: String?,
    val inboundCt: FreighAiChargeType?,
    val outboundChargeTypeId: String?,
    val outboundCt: FreighAiChargeType?,
    val catalogByCode: Map<String, ServiceCatalog>,
    val warnings: List<DataQualityWarning>
)

private data class BillingContext(
    val profile: CustomerBillingProfile,
    val storageLines: List<StorageLine>,
    val movementLines: List<MovementLine>,
    val serviceLines: List<ServiceLine>,
    val subtotal: BigDecimal,
    val totalVat: BigDecimal,
    val grandTotal: BigDecimal,
    val minimumChargeApplied: BigDecimal?,
    val warnings: List<DataQualityWarning>,
    /** Phase B: raw aggregator outputs threaded through for cost snapshot writes. */
    val occupancyResult: OccupancyResult? = null,
    val inboundResult: InboundMovementResult? = null,
    val outboundResult: OutboundMovementResult? = null,
    val serviceAggregated: Map<com.wmspro.tenant.billing.invoice.aggregator.ServiceLineKey, AggregatedServiceLine> = emptyMap(),
    val catalogByCode: Map<String, ServiceCatalog> = emptyMap(),
    /** Phase B: tenant cost defaults snapshotted at build time. */
    val tenantCostDefaults: TenantOperationalCosts? = null,
    val supplierExpenses: List<com.wmspro.tenant.billing.adjustment.SupplierExpense> = emptyList(),
    /** Per-warehouse invoicing: the warehouse these lines belong to. Null when billed as one. */
    val warehouseId: String? = null,
    val warehouseName: String? = null,
    val countingRules: CountingRules = CountingRules.LEGACY
) {
    fun isEmpty(): Boolean =
        storageLines.isEmpty() && movementLines.isEmpty() && serviceLines.isEmpty() && supplierExpenses.isEmpty()

    fun toFreighAiLineItems(): List<FreighAiInvoiceLineItem> {
        // Phase E: build a tagged buffer in the same emission order today's
        // code uses, then hand it to [consolidateFreighAiLines] which folds
        // sibling SERVICE lines into their matching MOVEMENT/STORAGE anchor
        // by chargeTypeId. Groups without a SERVICE keep today's behavior.
        val tagged = mutableListOf<TaggedFreighAiLine>()
        var idx = 0
        storageLines.forEach {
            // Phase H.2: flat-fee storage lines (Phase H.1 fallback for
            // pure-minimum customers without a per-CBM-d rate) carry
            // cbmDays=0, ratePerDay=0, amount=minimum. FreighAi rejects
            // 0 × 0 lines ("Line item must have either debit or credit
            // greater than zero"), so translate them to 1 month × amount
            // at the boundary while keeping the WMS-side flat-fee shape.
            val isFlatFee = it.cbmDays.signum() == 0 && it.ratePerDay.signum() == 0
            tagged += TaggedFreighAiLine(
                item = FreighAiInvoiceLineItem(
                    description = it.description,
                    quantity = if (isFlatFee) BigDecimal.ONE else it.cbmDays,
                    unit = if (isFlatFee) "month" else "CBM-day",
                    unitPrice = if (isFlatFee) it.amount else it.ratePerDay,
                    chargeTypeId = it.freighaiChargeTypeId,
                    vatPercent = it.vatPercent,
                    vatAmount = it.vatAmount
                ),
                source = FreighAiLineSource.STORAGE,
                originalIndex = idx++
            )
        }
        movementLines.filter { it.direction == MovementDirection.INBOUND }.forEach {
            tagged += TaggedFreighAiLine(
                item = FreighAiInvoiceLineItem(
                    description = it.description,
                    quantity = it.totalCbm,
                    unit = "CBM",
                    unitPrice = it.ratePerCbm,
                    chargeTypeId = it.freighaiChargeTypeId,
                    vatPercent = it.vatPercent,
                    vatAmount = it.vatAmount
                ),
                source = FreighAiLineSource.MOVEMENT,
                originalIndex = idx++
            )
        }
        movementLines.filter { it.direction == MovementDirection.OUTBOUND }.forEach {
            tagged += TaggedFreighAiLine(
                item = FreighAiInvoiceLineItem(
                    description = it.description,
                    quantity = it.totalCbm,
                    unit = "CBM",
                    unitPrice = it.ratePerCbm,
                    chargeTypeId = it.freighaiChargeTypeId,
                    vatPercent = it.vatPercent,
                    vatAmount = it.vatAmount
                ),
                source = FreighAiLineSource.MOVEMENT,
                originalIndex = idx++
            )
        }
        serviceLines.forEach {
            tagged += TaggedFreighAiLine(
                item = FreighAiInvoiceLineItem(
                    description = it.description,
                    quantity = it.quantity,
                    unit = it.unit,
                    unitPrice = it.ratePerUnit,
                    chargeTypeId = it.freighaiChargeTypeId,
                    vatPercent = it.vatPercent,
                    vatAmount = it.vatAmount
                ),
                source = FreighAiLineSource.SERVICE,
                originalIndex = idx++
            )
        }
        return consolidateFreighAiLines(tagged)
    }
}
