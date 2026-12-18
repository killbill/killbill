/*
 * Copyright 2020-2026 Equinix, Inc
 * Copyright 2014-2026 The Billing Project, LLC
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

import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import javax.annotation.Nullable;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.InvoicePluginDispatcher;
import org.killbill.billing.invoice.InvoicePluginDispatcher.AdditionalInvoiceItemsResult;
import org.killbill.billing.invoice.InvoicePluginDispatcher.PriorCallResult;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.commons.utils.Preconditions;
import org.killbill.commons.utils.Strings;

import static org.killbill.billing.invoice.InvoiceDispatcher.INVOICE_SEQUENCE_NUMBER;

/**
 * Invoice plugin protocol of one API operation: priorCall (on creation), getAdditionalInvoiceItems for each invoice, then
 * onSuccessCall for each invoice or onFailureCall. The plugin properties returned by each call are handed to the next one.
 * <p>
 * One instance per logical operation; not thread-safe, not reusable. It does not lock, prepare, persist or open a transaction:
 * the calling service owns these steps and calls {@link #complete} exactly once, from its finally block, after the lock release.
 * <p>
 * Extracted from the plugin calls of {@link InvoiceApiHelper}'s {@code dispatchToInvoicePluginsAndInsertItems(...)}
 * (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L79-L176">original source</a>), which keeps its signature and now uses this class, as does
 * {@link RefundCorrectionRecorder}. The API-call constants and the plugin property hand-over are unchanged.
 */
public final class InvoicePluginExecution {

    // Invoked by User API call
    private static final LocalDate TARGET_DATE = null;
    private static final List<Invoice> EXISTING_INVOICES = null;
    private static final boolean IS_RESCHEDULED = false;

    private final InvoicePluginDispatcher invoicePluginDispatcher;
    private final InvoiceDao dao;
    private final boolean isDryRun;
    private final CallContext callContext;
    private final InternalCallContext internalCallContext;

    // Keep track of properties as they can be updated by plugins at each call
    private Iterable<PluginProperty> pluginProperties;
    private boolean completed = false;

    private InvoicePluginExecution(final InvoicePluginDispatcher invoicePluginDispatcher,
                                   final InvoiceDao dao,
                                   final boolean isDryRun,
                                   final Iterable<PluginProperty> pluginProperties,
                                   final CallContext callContext,
                                   final InternalCallContext internalCallContext) {
        this.invoicePluginDispatcher = invoicePluginDispatcher;
        this.dao = dao;
        this.isDryRun = isDryRun;
        this.pluginProperties = pluginProperties;
        this.callContext = callContext;
        this.internalCallContext = internalCallContext;
    }

    /**
     * Calls priorCall. Nothing has to be completed if this throws. Extracted unchanged (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L96-L101">original source</a>).
     *
     * @throws InvoiceApiException INVOICE_PLUGIN_API_ABORTED if a plugin aborts or reschedules (unsupported for API calls)
     */
    public static InvoicePluginExecution start(final InvoicePluginDispatcher invoicePluginDispatcher,
                                               final InvoiceDao dao,
                                               final boolean isDryRun,
                                               final Iterable<PluginProperty> inputProperties,
                                               final CallContext callContext,
                                               final InternalCallContext internalCallContext) throws InvoiceApiException {
        final PriorCallResult priorCallResult = invoicePluginDispatcher.priorCall(TARGET_DATE, EXISTING_INVOICES, isDryRun, IS_RESCHEDULED, callContext, inputProperties, internalCallContext);
        if (priorCallResult.getRescheduleDate() != null) {
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED, "delayed scheduling is unsupported for API calls");
        }
        return new InvoicePluginExecution(invoicePluginDispatcher, dao, isDryRun, priorCallResult.getPluginProperties(), callContext, internalCallContext);
    }

    /**
     * Hands each invoice to the plugins (which may add items to it) and converts the result for persistence,
     * applying the INVOICE_SEQUENCE_NUMBER property if a plugin set it. Extracted from the plugin loop
     * (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L113-L137">original source</a>); #2332 added {@code immutableMode} (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L162-L186">checkpoint</a>).
     */
    public List<InvoiceModelDao> updateInvoices(final Iterable<DefaultInvoice> invoicesForPlugins, final boolean immutableMode) throws InvoiceApiException {
        final List<InvoiceModelDao> invoiceModelDaos = new LinkedList<InvoiceModelDao>();
        for (final DefaultInvoice invoiceForPlugin : invoicesForPlugins) {

            // Call plugin(s)
            final AdditionalInvoiceItemsResult itemsResult = invoicePluginDispatcher.updateOriginalInvoiceWithPluginInvoiceItems(invoiceForPlugin, isDryRun, callContext, pluginProperties, TARGET_DATE, EXISTING_INVOICES, IS_RESCHEDULED, immutableMode, internalCallContext);
            // Could be a bit weird for a plugin to keep updating properties for each invoice
            pluginProperties = itemsResult.getPluginProperties();

            // Transformation to InvoiceModelDao
            final InvoiceModelDao invoiceModelDao = new InvoiceModelDao(invoiceForPlugin);

            final PluginProperty invoiceSequenceNumber = StreamSupport.stream(pluginProperties.spliterator(), false)
                                                                      .filter(pp -> INVOICE_SEQUENCE_NUMBER.equals(pp.getKey()))
                                                                      .findFirst()
                                                                      .orElse(null);
            if (invoiceSequenceNumber != null && !Strings.isNullOrEmpty(invoiceSequenceNumber.getValue().toString())) {
                invoiceModelDao.setInvoiceNumber(Integer.valueOf(invoiceSequenceNumber.getValue().toString()));
            }

            final List<InvoiceItem> invoiceItems = invoiceForPlugin.getInvoiceItems();
            final List<InvoiceItemModelDao> invoiceItemModelDaos = toInvoiceItemModelDao(invoiceItems);
            invoiceModelDao.addInvoiceItems(invoiceItemModelDaos);

            // Keep track of modified invoices
            invoiceModelDaos.add(invoiceModelDao);
        }
        return invoiceModelDaos;
    }

    /**
     * On success, calls onSuccessCall for each invoice handed to the plugins, refreshed from disk; otherwise calls onFailureCall once.
     *
     * Extracted from the original finally block (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L167-L174">original source</a>). New: the guard against a second call.
     *
     * @param invoicesForPlugins the invoices handed to the plugins, required on success
     */
    public void complete(final boolean success, @Nullable final Iterable<? extends Invoice> invoicesForPlugins) throws InvoiceApiException {
        Preconditions.checkState(!completed, "Invoice plugin execution already completed");
        completed = true;

        if (success) {
            for (final Invoice invoiceForPlugin : invoicesForPlugins) {
                final DefaultInvoice refreshedInvoice = new DefaultInvoice(dao.getById(invoiceForPlugin.getId(), internalCallContext));
                invoicePluginDispatcher.onSuccessCall(TARGET_DATE, refreshedInvoice, EXISTING_INVOICES, isDryRun, IS_RESCHEDULED, callContext, pluginProperties, internalCallContext);
            }
        } else {
            invoicePluginDispatcher.onFailureCall(TARGET_DATE, null, EXISTING_INVOICES, isDryRun, IS_RESCHEDULED, callContext, pluginProperties, internalCallContext);
        }
    }

    /**
     * Moved unchanged (made static) from {@link InvoiceApiHelper} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/api/InvoiceApiHelper.java#L252-L256">original source</a>), which no longer uses it.
     */
    private static List<InvoiceItemModelDao> toInvoiceItemModelDao(final Collection<InvoiceItem> invoiceItems) {
        return invoiceItems.stream()
                           .map(InvoiceItemModelDao::new)
                           .collect(Collectors.toUnmodifiableList());
    }
}
