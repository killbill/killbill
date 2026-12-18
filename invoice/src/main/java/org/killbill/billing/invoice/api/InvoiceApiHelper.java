/*
 * Copyright 2014-2018 Groupon, Inc
 * Copyright 2014-2018 The Billing Project, LLC
 *
 * The Billing Project licenses this file to you under the Apache License, version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License.  You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.killbill.billing.invoice.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.annotation.Nullable;
import jakarta.inject.Inject;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoicePluginDispatcher;
import org.killbill.billing.invoice.api.WithAccountLockAndCorrection.InvoiceWithCorrection;
import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.dao.ExistingInvoiceMetadata;
import org.killbill.billing.invoice.dao.ImmutableInvoiceCreationService;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.InvoiceItemCatalogBase;
import org.killbill.billing.invoice.model.InvoiceItemFactory;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.util.UUIDs;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.config.definition.InvoiceConfig;
import org.killbill.billing.util.globallocker.LockerType;
import org.killbill.commons.locker.GlobalLock;
import org.killbill.commons.locker.GlobalLocker;
import org.killbill.commons.locker.LockFailedException;
import org.killbill.commons.utils.Preconditions;

public class InvoiceApiHelper {

    private final InvoicePluginDispatcher invoicePluginDispatcher;
    private final InvoiceDao dao;
    private final ImmutableInvoiceCreationService immutableInvoiceCreationService;
    private final GlobalLocker locker;
    private final InternalCallContextFactory internalCallContextFactory;
    private final InvoiceConfig invoiceConfig;

    @Inject
    public InvoiceApiHelper(final InvoicePluginDispatcher invoicePluginDispatcher,
                            final InvoiceDao dao,
                            final ImmutableInvoiceCreationService immutableInvoiceCreationService,
                            final GlobalLocker locker,
                            final InvoiceConfig invoiceConfig,
                            final InternalCallContextFactory internalCallContextFactory) {
        this.invoicePluginDispatcher = invoicePluginDispatcher;
        this.dao = dao;
        this.immutableInvoiceCreationService = immutableInvoiceCreationService;
        this.locker = locker;
        this.invoiceConfig = invoiceConfig;
        this.internalCallContextFactory = internalCallContextFactory;
    }

    public List<InvoiceItem> dispatchToInvoicePluginsAndInsertItems(final UUID accountId,
                                                                    final boolean isDryRun,
                                                                    final WithAccountLock withAccountLock,
                                                                    final LinkedList<PluginProperty> inputProperties,
                                                                    final boolean insertItems,
                                                                    final CallContext contextMaybeWithoutAccountId) throws InvoiceApiException {
        return dispatchToInvoicePluginsAndInsertItems(accountId, isDryRun, withAccountLock, inputProperties, insertItems, false, contextMaybeWithoutAccountId);
    }

    /**
     * Same as above, with the immutable mode captured by the caller, handed to the plugin guard and to the DAO guard.
     * <p>
     * Steps: plugin execution start (priorCall), account lock, preparation (exactly one call: prepareInvoicesWithCorrection for a
     * {@link WithAccountLockAndCorrection}, prepareInvoices otherwise), invoice plugins, persistence in one transaction, lock release,
     * plugin execution completion. A prepared correction invoice is persisted with its descriptor (immutable mode only).
     */
    public List<InvoiceItem> dispatchToInvoicePluginsAndInsertItems(final UUID accountId,
                                                                    final boolean isDryRun,
                                                                    final WithAccountLock withAccountLock,
                                                                    final LinkedList<PluginProperty> inputProperties,
                                                                    final boolean insertItems,
                                                                    final boolean immutableMode,
                                                                    final CallContext contextMaybeWithoutAccountId) throws InvoiceApiException {
        final InternalCallContext internalCallContext = internalCallContextFactory.createInternalCallContext(accountId, contextMaybeWithoutAccountId);
        final CallContext context = internalCallContextFactory.createCallContext(internalCallContext);

        final InvoicePluginExecution pluginExecution = startPluginExecution(isDryRun, inputProperties, context, internalCallContext);

        boolean success = false;
        GlobalLock lock = null;
        Iterable<DefaultInvoice> invoicesForPlugins = null;
        try {
            lock = lockAccount(accountId);

            final InvoiceWithCorrection preparedInvoices = prepareInvoices(withAccountLock);
            invoicesForPlugins = preparedInvoices.invoices();
            final CorrectionDescriptor correctionDescriptor = preparedInvoices.descriptor();
            Preconditions.checkState(correctionDescriptor == null || (insertItems && immutableMode),
                                     "A correction invoice is only persisted (insertItems) in immutable mode: " + correctionDescriptor);

            if (insertItems) {
                // Copied before the plugins see the prepared correction invoice
                final ExpectedAdjustments expectedAdjustments = correctionDescriptor != null ? ExpectedAdjustments.of(invoicesForPlugins) : null;
                final List<InvoiceModelDao> invoiceModelDaos = pluginExecution.updateInvoices(invoicesForPlugins, immutableMode);
                if (expectedAdjustments != null) {
                    expectedAdjustments.assertUnchangedByPlugins(invoiceModelDaos);
                }
                final ExistingInvoiceMetadata existingInvoiceMetadata = loadExistingInvoiceMetadata(invoicesForPlugins, internalCallContext);

                final List<InvoiceItemModelDao> createdInvoiceItems = createInvoices(invoiceModelDaos, correctionDescriptor, existingInvoiceMetadata, immutableMode, internalCallContext);
                success = true;

                return fromInvoiceItemModelDao(createdInvoiceItems);
            } else {
                success = true;
                return Collections.emptyList();
            }
        } finally {
            if (lock != null) {
                lock.release();
            }
            pluginExecution.complete(success, invoicesForPlugins);
        }
    }

    // The only call to the preparation: the inherited prepareInvoices() of a WithAccountLockAndCorrection would drop the descriptor
    private static InvoiceWithCorrection prepareInvoices(final WithAccountLock withAccountLock) throws InvoiceApiException {
        if (withAccountLock instanceof WithAccountLockAndCorrection) {
            return ((WithAccountLockAndCorrection) withAccountLock).prepareInvoicesWithCorrection();
        }
        return new InvoiceWithCorrection(withAccountLock.prepareInvoices(), null);
    }

    private List<InvoiceItemModelDao> createInvoices(final List<InvoiceModelDao> invoiceModelDaos,
                                                     @Nullable final CorrectionDescriptor correctionDescriptor,
                                                     final ExistingInvoiceMetadata existingInvoiceMetadata,
                                                     final boolean immutableMode,
                                                     final InternalCallContext internalCallContext) throws InvoiceApiException {
        if (immutableMode) {
            return immutableInvoiceCreationService.createInvoices(invoiceModelDaos, correctionDescriptor, null, Collections.emptySet(), null, existingInvoiceMetadata, true, internalCallContext);
        }
        // The preparation invariant (checked before the invoice plugins) guarantees there is no correction descriptor here
        return dao.createInvoices(invoiceModelDaos, null, Collections.emptySet(), null, existingInvoiceMetadata, true, internalCallContext);
    }

    /**
     * Starts the invoice plugin protocol of one API operation (priorCall). The caller must {@link InvoicePluginExecution#complete} it.
     */
    public InvoicePluginExecution startPluginExecution(final boolean isDryRun,
                                                       final Iterable<PluginProperty> inputProperties,
                                                       final CallContext context,
                                                       final InternalCallContext internalCallContext) throws InvoiceApiException {
        return InvoicePluginExecution.start(invoicePluginDispatcher, dao, isDryRun, inputProperties, context, internalCallContext);
    }

    /**
     * Takes the account lock shared by the invoice and payment operations. The caller must release it.
     */
    public GlobalLock lockAccount(final UUID accountId) throws InvoiceApiException {
        try {
            return locker.lockWithNumberOfTries(LockerType.ACCNT_INV_PAY.toString(), accountId.toString(), invoiceConfig.getMaxGlobalLockRetries());
        } catch (final LockFailedException e) {
            throw new InvoiceApiException(e, ErrorCode.UNEXPECTED_ERROR, "Failed to process invoice items: failed to acquire lock");
        }
    }

    // State on disk of the supplied invoices (those not on disk yet are skipped), to be handed to the invoice persistence
    private ExistingInvoiceMetadata loadExistingInvoiceMetadata(final Iterable<? extends Invoice> invoicesForPlugins, final InternalCallContext internalCallContext) {
        final List<Invoice> invoices = new LinkedList<>();
        for (final Invoice invoice : invoicesForPlugins) {
            try {
                final Invoice invoiceFromDB = new DefaultInvoice(dao.getById(invoice.getId(), internalCallContext));
                if (invoiceFromDB != null) {
                    invoices.add(invoiceFromDB);
                }
            } catch (final InvoiceApiException e) { //invoice not present in DB, do nothing
            }
        }
        return new ExistingInvoiceMetadata(invoices);
    }

    /**
     * Create an adjustment for a given invoice item. This just creates the object in memory, it doesn't write it to disk.
     *
     * @param invoiceToBeAdjusted the invoice
     * @param invoiceItemId       the invoice item id to adjust
     * @param positiveAdjAmount   the amount to adjust. Pass null to adjust the full amount of the original item
     * @param currency            the currency of the amount. Pass null to default to the original currency used
     * @param effectiveDate       adjustment effective date, in the account timezone
     * @return the adjustment item
     */
    public InvoiceItem createAdjustmentItem(final Invoice invoiceToBeAdjusted,
                                            final UUID invoiceItemId,
                                            @Nullable final BigDecimal positiveAdjAmount,
                                            @Nullable final Currency currency,
                                            final LocalDate effectiveDate,
                                            final String description,
                                            @Nullable final String itemDetails,
                                            final InternalCallContext context) throws InvoiceApiException {
        return createAdjustmentItem(invoiceToBeAdjusted, invoiceToBeAdjusted.getId(), invoiceItemId, positiveAdjAmount, currency, effectiveDate, description, itemDetails, context);
    }

    /**
     * Same as above, but the adjustment is created on targetInvoiceId (e.g. a correction invoice), while the item and the
     * maximum adjustable amount are validated against invoiceToBeAdjusted.
     */
    public InvoiceItem createAdjustmentItem(final Invoice invoiceToBeAdjusted,
                                            final UUID targetInvoiceId,
                                            final UUID invoiceItemId,
                                            @Nullable final BigDecimal positiveAdjAmount,
                                            @Nullable final Currency currency,
                                            final LocalDate effectiveDate,
                                            final String description,
                                            @Nullable final String itemDetails,
                                            final InternalCallContext context) throws InvoiceApiException {

        final InvoiceItem invoiceItemToBeAdjusted = invoiceToBeAdjusted.getInvoiceItems().stream()
                .filter(input -> input.getId().equals(invoiceItemId))
                .findFirst()
                .orElseThrow(() -> new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId));

        // Check the specified currency matches the one of the existing invoice
        final Currency currencyForAdjustment = Objects.requireNonNullElse(currency, invoiceItemToBeAdjusted.getCurrency());
        if (invoiceItemToBeAdjusted.getCurrency() != currencyForAdjustment) {
            throw new InvoiceApiException(ErrorCode.CURRENCY_INVALID, currency, invoiceItemToBeAdjusted.getCurrency());
        }

        // Reuse the same logic we have for refund with item adjustment
        final Map<UUID, BigDecimal> input = new HashMap<UUID, BigDecimal>();
        input.put(invoiceItemId, positiveAdjAmount);

        final Map<UUID, BigDecimal> output = dao.computeItemAdjustments(invoiceToBeAdjusted.getId().toString(), input, context);

        // Nothing to adjust
        if (output.get(invoiceItemId) == null) {
            return null;
        }

        // If we pass that stage, it means the validation succeeded so we just need to extract resulting amount and negate the result.
        final BigDecimal amountToAdjust = output.get(invoiceItemId).negate();
        // Finally, create the adjustment

        return new InvoiceItemCatalogBase(UUIDs.randomUUID(),
                                          context.getCreatedDate(),
                                          targetInvoiceId,
                                          invoiceItemToBeAdjusted.getAccountId(),
                                          null,
                                          null,
                                          description,
                                          invoiceItemToBeAdjusted.getProductName(),
                                          invoiceItemToBeAdjusted.getPlanName(),
                                          invoiceItemToBeAdjusted.getPhaseName(),
                                          invoiceItemToBeAdjusted.getUsageName(),
                                          invoiceItemToBeAdjusted.getCatalogEffectiveDate(),
                                          effectiveDate,
                                          effectiveDate,
                                          amountToAdjust,
                                          null,
                                          currencyForAdjustment,
                                          invoiceItemToBeAdjusted.getId(),
                                          null,
                                          itemDetails,
                                          InvoiceItemType.ITEM_ADJ);
    }

    private static List<InvoiceItem> fromInvoiceItemModelDao(final Collection<InvoiceItemModelDao> invoiceItemModelDaos) {
        return invoiceItemModelDaos.stream()
                .map(InvoiceItemFactory::fromModelDao)
                .collect(Collectors.toUnmodifiableList());
    }
}
