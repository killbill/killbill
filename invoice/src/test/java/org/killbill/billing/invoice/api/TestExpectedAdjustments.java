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

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteNoDB;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.testng.Assert;
import org.testng.annotations.Test;

// #2332 (RC-002, R2-001, AD-078/079, R2-002): snapshot of the requested item adjustments, checked after the invoice plugins
public class TestExpectedAdjustments extends InvoiceTestSuiteNoDB {

    private static final LocalDate DATE = new LocalDate(2026, 1, 1);

    private final UUID accountId = UUID.randomUUID();
    private final UUID correctionInvoiceId = UUID.randomUUID();
    private final UUID otherInvoiceId = UUID.randomUUID();
    private final UUID correctedItemId = UUID.randomUUID();
    private final UUID adjustmentId = UUID.randomUUID();

    @Test(groups = "fast")
    public void testUnchangedAdjustmentIsAccepted() throws Exception {
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared()));

        expected.assertUnchangedByPlugins(List.of(dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00"))));
        // Amounts are compared with compareTo: a different scale is the same amount
        expected.assertUnchangedByPlugins(List.of(dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5"))));
    }

    @Test(groups = "fast")
    public void testChangedAdjustmentIsRefused() throws Exception {
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared()));

        assertAborted(expected, dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-4.99")));
        assertAborted(expected, dispatched(correctionInvoiceId, adjustment(adjustmentId, otherInvoiceId, correctedItemId, Currency.USD, "-5.00")));
        assertAborted(expected, dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, UUID.randomUUID(), Currency.USD, "-5.00")));
        assertAborted(expected, dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.EUR, "-5.00")));
        // Same id, another type
        assertAborted(expected, dispatched(correctionInvoiceId, new InvoiceItemModelDao(new TaxInvoiceItem(adjustmentId, correctionInvoiceId, accountId, null, "tax", DATE, new BigDecimal("-5.00"), Currency.USD, correctedItemId))));
        // Removed
        assertAborted(expected, dispatched(correctionInvoiceId));
        // Duplicated
        assertAborted(expected, dispatched(correctionInvoiceId,
                                           adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00"),
                                           adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00")));
    }

    @Test(groups = "fast")
    public void testSnapshotIsNotChangedByLaterChangesOfThePreparedInvoice() throws Exception {
        final DefaultInvoice prepared = prepared();
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared));
        prepared.getInvoiceItems().clear();

        assertAborted(expected, dispatched(correctionInvoiceId));
        expected.assertUnchangedByPlugins(List.of(dispatched(correctionInvoiceId, adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00"))));
    }

    @Test(groups = "fast")
    public void testUnrequestedAdjustmentIsRefused() throws Exception {
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared()));
        final InvoiceItemModelDao requested = adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00");

        assertAborted(expected, dispatched(correctionInvoiceId, requested, adjustment(UUID.randomUUID(), correctionInvoiceId, correctedItemId, Currency.USD, "-1.00")));
        // Whatever its invoice, e.g. an adjustment of an unrelated DRAFT invoice
        assertAborted(expected, dispatched(correctionInvoiceId, requested), dispatched(otherInvoiceId, adjustment(UUID.randomUUID(), otherInvoiceId, UUID.randomUUID(), Currency.USD, "-1.00")));
    }

    @Test(groups = "fast")
    public void testTaxReversalOfCorrectedItemMustBeOnTheCorrectionInvoice() throws Exception {
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared()));
        final InvoiceItemModelDao requested = adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00");

        expected.assertUnchangedByPlugins(List.of(dispatched(correctionInvoiceId, requested, tax(correctionInvoiceId, correctedItemId, "-0.50"))));
        assertAborted(expected, dispatched(correctionInvoiceId, requested), dispatched(otherInvoiceId, tax(otherInvoiceId, correctedItemId, "-0.50")));
    }

    @Test(groups = "fast")
    public void testOtherItemsAreNotChecked() throws Exception {
        final ExpectedAdjustments expected = ExpectedAdjustments.of(List.of(prepared()));
        final InvoiceItemModelDao requested = adjustment(adjustmentId, correctionInvoiceId, correctedItemId, Currency.USD, "-5.00");

        // Unrelated DRAFT work, a positive tax linked to the corrected item, a reversal of an item that is not corrected
        final InvoiceItemModelDao charge = new InvoiceItemModelDao(new ExternalChargeInvoiceItem(otherInvoiceId, accountId, null, "charge", DATE, null, BigDecimal.TEN, Currency.USD, null));
        expected.assertUnchangedByPlugins(List.of(dispatched(correctionInvoiceId, requested),
                                                  dispatched(otherInvoiceId, charge, tax(otherInvoiceId, correctedItemId, "0.50"), tax(otherInvoiceId, UUID.randomUUID(), "-0.50"))));
    }

    private DefaultInvoice prepared() {
        final DefaultInvoice invoice = new DefaultInvoice(correctionInvoiceId, accountId, null, DATE, DATE, Currency.USD, false, InvoiceStatus.COMMITTED);
        invoice.addInvoiceItem(new ItemAdjInvoiceItem(adjustmentId, null, correctionInvoiceId, accountId, DATE, "correction", new BigDecimal("-5.00"), Currency.USD, correctedItemId, null));
        return invoice;
    }

    private InvoiceItemModelDao adjustment(final UUID id, final UUID invoiceId, final UUID linkedItemId, final Currency currency, final String amount) {
        return new InvoiceItemModelDao(new ItemAdjInvoiceItem(id, null, invoiceId, accountId, DATE, "correction", new BigDecimal(amount), currency, linkedItemId, null));
    }

    private InvoiceItemModelDao tax(final UUID invoiceId, final UUID linkedItemId, final String amount) {
        return new InvoiceItemModelDao(new TaxInvoiceItem(UUID.randomUUID(), invoiceId, accountId, null, "tax", DATE, new BigDecimal(amount), Currency.USD, linkedItemId));
    }

    private InvoiceModelDao dispatched(final UUID invoiceId, final InvoiceItemModelDao... items) {
        final InvoiceModelDao invoice = new InvoiceModelDao(new DefaultInvoice(invoiceId, accountId, null, DATE, DATE, Currency.USD, false, InvoiceStatus.COMMITTED));
        invoice.addInvoiceItems(List.of(items));
        return invoice;
    }

    private static void assertAborted(final ExpectedAdjustments expected, final InvoiceModelDao... dispatched) {
        try {
            expected.assertUnchangedByPlugins(List.of(dispatched));
            Assert.fail("Expected the invoice plugin changes to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_PLUGIN_API_ABORTED.getCode());
        }
    }
}
