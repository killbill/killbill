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

package org.killbill.billing.beatrix.integration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.joda.time.LocalDate;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.invoice.plugin.api.AdditionalItemsResult;
import org.killbill.billing.invoice.plugin.api.InvoiceContext;
import org.killbill.billing.invoice.plugin.api.InvoiceGroupingResult;
import org.killbill.billing.invoice.plugin.api.InvoicePluginApi;
import org.killbill.billing.invoice.plugin.api.OnFailureInvoiceResult;
import org.killbill.billing.invoice.plugin.api.OnSuccessInvoiceResult;
import org.killbill.billing.invoice.plugin.api.PriorInvoiceResult;
import org.killbill.billing.osgi.api.OSGIServiceDescriptor;
import org.killbill.billing.osgi.api.OSGIServiceRegistration;
import org.killbill.billing.payment.api.Payment;
import org.killbill.billing.payment.api.PaymentApiException;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.util.UUIDs;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.google.inject.Inject;

/**
 * Characterization tests (issue #2332, phase 4): they pin the CURRENT behavior of invoice plugins on COMMITTED invoices.
 * They do not implement or assume the immutable committed invoice feature.
 */
public class TestInvoicePluginOnCommittedInvoiceCharacterization extends TestIntegrationBase {

    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> pluginRegistry;

    private final CharacterizationPlugin plugin = new CharacterizationPlugin();

    @BeforeClass(groups = "slow")
    public void beforeClass() throws Exception {
        if (hasFailed()) {
            return;
        }
        super.beforeClass();
        pluginRegistry.registerService(new OSGIServiceDescriptor() {
            @Override
            public String getPluginSymbolicName() {
                return "CharacterizationPlugin";
            }

            @Override
            public String getPluginName() {
                return "CharacterizationPlugin";
            }

            @Override
            public String getRegistrationName() {
                return "CharacterizationPlugin";
            }
        }, plugin);
    }

    @BeforeMethod(groups = "slow")
    public void resetPlugin() {
        plugin.items = invoice -> null;
        plugin.calls.clear();
    }

    public static final class CharacterizationPlugin implements InvoicePluginApi {

        volatile Function<Invoice, List<InvoiceItem>> items = invoice -> null;
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        @Override
        public PriorInvoiceResult priorCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            return null;
        }

        @Override
        public AdditionalItemsResult getAdditionalInvoiceItems(final Invoice invoice, final boolean isDryRun, final Iterable<PluginProperty> pluginProperties, final InvoiceContext invoiceContext) {
            final List<InvoiceItem> res = items.apply(invoice);
            calls.add("invoice=" + invoice.getId() + " status=" + invoice.getStatus() + " items=" +
                      invoice.getInvoiceItems().stream().map(i -> i.getInvoiceItemType() + ":" + i.getAmount()).collect(Collectors.toList()) +
                      " returned=" + (res == null ? 0 : res.size()));
            return new AdditionalItemsResult() {
                @Override
                public List<InvoiceItem> getAdditionalItems() {
                    return res;
                }

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return null;
                }
            };
        }

        @Override
        public InvoiceGroupingResult getInvoiceGrouping(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> pluginProperties, final InvoiceContext context) {
            return null;
        }

        @Override
        public OnSuccessInvoiceResult onSuccessCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            return null;
        }

        @Override
        public OnFailureInvoiceResult onFailureCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            return null;
        }
    }

    private Account setupAccount() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));
        add_AUTO_PAY_OFF_Tag(account.getId(), org.killbill.billing.ObjectType.ACCOUNT);
        return account;
    }

    private InvoiceItem createCommittedExternalCharge(final Account account, final BigDecimal amount) throws Exception {
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final List<InvoiceItem> created = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(),
                                                                               List.of(new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), null, amount, account.getCurrency(), null)),
                                                                               true, null, callContext);
        assertListenerStatus();
        return created.get(0);
    }

    private static void dump(final String label, final Invoice invoice) {
        final String items = invoice.getInvoiceItems().stream()
                                    .map(i -> i.getInvoiceItemType() + ":" + i.getAmount().toPlainString() + (i.getLinkedItemId() != null ? "->" + i.getLinkedItemId().toString().substring(0, 8) : "") + "@" + i.getId().toString().substring(0, 8))
                                    .collect(Collectors.joining(", "));
        System.out.println("CHAR4 " + label + " invoice=" + invoice.getId() + " status=" + invoice.getStatus() + " balance=" + invoice.getBalance() + " cba=" + invoice.getCreditedAmount() + " items=[" + items + "]");
    }

    // Plugin returns the SAME id as an existing EXTERNAL_CHARGE of a COMMITTED invoice with a different amount, during an item adjustment API call
    @Test(groups = "slow")
    public void testPluginRewritesAmountOfExistingItemOnCommittedInvoice() throws Exception {
        final Account account = setupAccount();
        final InvoiceItem charge = createCommittedExternalCharge(account, new BigDecimal("100"));

        plugin.items = invoice -> {
            final InvoiceItem existing = invoice.getInvoiceItems().stream().filter(i -> i.getId().equals(charge.getId())).findFirst().orElseThrow();
            final InvoiceItem spy = Mockito.spy(existing);
            Mockito.doReturn(new BigDecimal("60")).when(spy).getAmount();
            return List.of(spy);
        };

        busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), charge.getInvoiceId(), charge.getId(), clock.getUTCToday(), BigDecimal.TEN, null, "adj", null, Collections.emptyList(), callContext);
        assertListenerStatus();

        final Invoice refreshed = invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext);
        dump("P1 committed invoice after plugin rewrite", refreshed);
        System.out.println("CHAR4 P1 plugin calls=" + plugin.calls);
        final InvoiceItem refreshedCharge = refreshed.getInvoiceItems().stream().filter(i -> i.getId().equals(charge.getId())).findFirst().orElseThrow();
        System.out.println("CHAR4 P1 original charge amount now=" + refreshedCharge.getAmount());
        // The plugin rewrote the amount of an existing item of a COMMITTED invoice in place
        Assert.assertEquals(refreshedCharge.getAmount().compareTo(new BigDecimal("60")), 0);
        Assert.assertEquals(refreshed.getBalance().compareTo(new BigDecimal("50")), 0);
    }

    // Plugin appends a brand new EXTERNAL_CHARGE + TAX to a COMMITTED invoice during an item adjustment API call
    @Test(groups = "slow")
    public void testPluginAppendsItemsToCommittedInvoice() throws Exception {
        final Account account = setupAccount();
        final InvoiceItem charge = createCommittedExternalCharge(account, new BigDecimal("100"));

        plugin.items = invoice -> {
            if (invoice.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.TAX)) {
                return null;
            }
            return List.of(new ExternalChargeInvoiceItem(UUIDs.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "plugin fee", clock.getUTCToday(), null, new BigDecimal("7"), invoice.getCurrency(), null),
                           new TaxInvoiceItem(UUIDs.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "plugin tax", clock.getUTCToday(), new BigDecimal("3"), invoice.getCurrency(), charge.getId()));
        };

        busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), charge.getInvoiceId(), charge.getId(), clock.getUTCToday(), BigDecimal.TEN, null, "adj", null, Collections.emptyList(), callContext);
        assertListenerStatus();

        dump("P2 committed invoice after plugin append", invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext));
        System.out.println("CHAR4 P2 plugin calls=" + plugin.calls);
        final Invoice refreshed = invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext);
        // New items from the plugin were appended to the COMMITTED invoice: 100 - 10 (ITEM_ADJ) + 7 (EXTERNAL_CHARGE) + 3 (TAX)
        Assert.assertEquals(refreshed.getInvoiceItems().size(), 4);
        Assert.assertEquals(refreshed.getBalance().compareTo(new BigDecimal("100")), 0);
    }

    // Plugin returns an item whose ID is the ID of an item on ANOTHER (older) COMMITTED invoice; the item itself targets the invoice under construction (no invoiceId override)
    @Test(groups = "slow")
    public void testPluginReusingItemIdOfOtherCommittedInvoice() throws Exception {
        final Account account = setupAccount();
        final InvoiceItem oldCharge = createCommittedExternalCharge(account, new BigDecimal("100"));

        plugin.items = invoice -> {
            if (invoice.getInvoiceItems().stream().noneMatch(i -> i.getAmount().compareTo(new BigDecimal("50")) == 0)) {
                return null;
            }
            // Same id as the old invoice's item, no invoiceId => should land on the invoice under construction
            return List.of(new ExternalChargeInvoiceItem(oldCharge.getId(), null, null, invoice.getAccountId(), null, "hijack", clock.getUTCToday(), null, new BigDecimal("1"), invoice.getCurrency(), null));
        };

        // Observed: rejected by the DB primary key (not by dispatcher validation); the old invoice is untouched
        try {
            invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(),
                                                 List.of(new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), null, new BigDecimal("50"), account.getCurrency(), null)),
                                                 true, null, callContext);
            Assert.fail("expected failure");
        } catch (final RuntimeException e) {
            System.out.println("CHAR4 P4 failure=" + e);
        }

        final Invoice oldInvoice = invoiceUserApi.getInvoice(oldCharge.getInvoiceId(), callContext);
        dump("P4 OLD committed invoice after rejected id reuse", oldInvoice);
        Assert.assertEquals(oldInvoice.getInvoiceItems().size(), 1);
        Assert.assertEquals(oldInvoice.getInvoiceItems().get(0).getAmount().compareTo(new BigDecimal("100")), 0);
    }

    // Refund with item adjustment + plugin tax reversal: what does the plugin see, where do its items land, what does a duplicate refund (same external key) do
    @Test(groups = "slow")
    public void testRefundWithPluginTaxReversalAndIdempotency() throws Exception {
        final Account account = setupAccount();

        // The plugin adds a TAX (10) linked to each EXTERNAL_CHARGE without tax, and a negative TAX linked to each adjusted item without reversal
        plugin.items = invoice -> {
            final List<InvoiceItem> res = new ArrayList<>();
            for (final InvoiceItem item : invoice.getInvoiceItems()) {
                if (item.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE) {
                    final boolean hasTax = invoice.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.TAX && item.getId().equals(i.getLinkedItemId()) && i.getAmount().signum() > 0);
                    if (!hasTax) {
                        res.add(new TaxInvoiceItem(UUIDs.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "tax", clock.getUTCToday(), BigDecimal.TEN, invoice.getCurrency(), item.getId()));
                    }
                    final boolean adjusted = invoice.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ && item.getId().equals(i.getLinkedItemId()));
                    final boolean reversed = invoice.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.TAX && item.getId().equals(i.getLinkedItemId()) && i.getAmount().signum() < 0);
                    if (hasTax && adjusted && !reversed) {
                        res.add(new TaxInvoiceItem(UUIDs.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "tax reversal", clock.getUTCToday(), BigDecimal.TEN.negate(), invoice.getCurrency(), item.getId()));
                    }
                }
            }
            return res;
        };

        final InvoiceItem charge = createCommittedExternalCharge(account, new BigDecimal("100"));
        final Invoice original = invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext);
        dump("P3 after creation (tax added by plugin)", original);

        // Pay 110
        remove_AUTO_PAY_OFF_Tag(account.getId(), org.killbill.billing.ObjectType.ACCOUNT, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        final Payment payment = paymentApi.getAccountPayments(account.getId(), false, false, Collections.emptyList(), callContext).get(0);
        dump("P3 after payment", invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext));
        System.out.println("CHAR4 P3 payment amount=" + payment.getPurchasedAmount() + " plugin calls so far=" + plugin.calls.size());

        final int callsBefore = plugin.calls.size();
        final Map<UUID, BigDecimal> iias = new HashMap<>();
        iias.put(charge.getId(), null);
        final String key = "refund-key-" + UUID.randomUUID();

        // One INVOICE_ADJUSTMENT comes from the refund transaction, a second one from the plugin dispatch that runs after it (observed in a first run)
        busHandler.pushExpectedEvents(NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_ADJUSTMENT);
        final InvoicePayment refund = invoicePaymentApi.createRefundForInvoicePayment(true, iias, account, payment.getId(), new BigDecimal("100"), payment.getCurrency(), null, key,
                                                                                      Collections.emptyList(), PAYMENT_OPTIONS, callContext);
        assertListenerStatus();
        dump("P3 after first refund", invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext));
        System.out.println("CHAR4 P3 refund1 id=" + refund.getId() + " plugin calls during refund=" + plugin.calls.subList(callsBefore, plugin.calls.size()));

        final int callsAfterFirst = plugin.calls.size();
        boolean secondRefundRejected = false;
        try {
            final InvoicePayment refund2 = invoicePaymentApi.createRefundForInvoicePayment(true, iias, account, payment.getId(), new BigDecimal("100"), payment.getCurrency(), null, key,
                                                                                           Collections.emptyList(), PAYMENT_OPTIONS, callContext);
            System.out.println("CHAR4 P3 refund2 (same key) returned id=" + refund2.getId());
        } catch (final PaymentApiException e) {
            secondRefundRejected = true;
            System.out.println("CHAR4 P3 refund2 (same key) threw " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        Thread.sleep(3000);
        dump("P3 after second refund call (same key)", invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext));
        System.out.println("CHAR4 P3 plugin calls during 2nd refund=" + plugin.calls.subList(callsAfterFirst, plugin.calls.size()));
        Assert.assertNotNull(refund);
        // The payment layer rejects the duplicate key before the invoice layer and the plugin are reached
        Assert.assertTrue(secondRefundRejected);
        Assert.assertEquals(plugin.calls.size(), callsAfterFirst);

        final Invoice finalInvoice = invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext);
        // ITEM_ADJ -100 (refund transaction) + TAX -10 (plugin, after the transaction) + CBA_ADJ +10, all on the original COMMITTED invoice
        Assert.assertEquals(finalInvoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 1);
        Assert.assertEquals(finalInvoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.TAX && i.getAmount().signum() < 0).count(), 1);
        Assert.assertEquals(finalInvoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.CBA_ADJ && i.getAmount().compareTo(BigDecimal.TEN) == 0).count(), 1);
    }
}
