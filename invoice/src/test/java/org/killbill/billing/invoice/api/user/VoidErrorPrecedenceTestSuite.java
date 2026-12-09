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

package org.killbill.billing.invoice.api.user;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.joda.time.DateTime;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.RepairAdjInvoiceItem;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 / IMP-004 (AD-015): error-code precedence of voidInvoice, run once per mode by the concrete subclasses
public abstract class VoidErrorPrecedenceTestSuite extends InvoiceTestSuiteWithEmbeddedDB {

    protected abstract boolean immutableMode();

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", Boolean.toString(immutableMode()));
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testModeIsAsConfigured() {
        Assert.assertEquals(invoiceConfig.isCommittedInvoiceImmutable(), immutableMode());
    }

    @Test(groups = "slow")
    public void testVoidPaidCommittedInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice invoice = createCommittedCharge(account, new BigDecimal("100.00"));
        final InternalCallContext context = internalCallContextFactory.createInternalCallContext(account.getId(), callContext);
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, UUID.randomUUID(), invoice.getId(), new DateTime(), new BigDecimal("100.00"), Currency.USD, Currency.USD, null, InvoicePaymentStatus.SUCCESS), context);

        assertVoidRefused(invoice, ErrorCode.CAN_NOT_VOID_INVOICE_THAT_IS_PAID);
    }

    @Test(groups = "slow")
    public void testVoidRepairedCommittedInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice invoice = createCommittedCharge(account, new BigDecimal("100.00"));
        final InternalCallContext context = internalCallContextFactory.createInternalCallContext(account.getId(), callContext);

        // A REPAIR_ADJ on another COMMITTED invoice, linked to the item of the invoice under test, marks it as repaired
        final DefaultInvoice other = new DefaultInvoice(account.getId(), clock.getUTCToday(), clock.getUTCToday(), Currency.USD, InvoiceStatus.COMMITTED);
        final InvoiceModelDao otherModel = new InvoiceModelDao(other);
        otherModel.addInvoiceItem(new InvoiceItemModelDao(new RepairAdjInvoiceItem(other.getId(), account.getId(), clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("-10.00"), Currency.USD, invoice.getInvoiceItems().get(0).getId())));
        invoiceDao.createInvoices(List.of(otherModel), null, Collections.emptySet(), null, null, false, false, context);

        assertVoidRefused(invoice, ErrorCode.CAN_NOT_VOID_INVOICE_THAT_IS_REPAIRED);
    }

    @Test(groups = "slow")
    public void testVoidCommittedInvoiceThatGeneratedUsedCredit() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final InvoiceItem credit = new CreditAdjInvoiceItem(null, account.getId(), clock.getUTCToday(), "credit", new BigDecimal("200.00"), accountCurrency, null);
        final UUID creditInvoiceId = invoiceUserApi.insertCredits(account.getId(), clock.getUTCToday(), List.of(credit), true, null, callContext).get(0).getInvoiceId();
        // Consumes 100 out of the 200 generated
        createCommittedCharge(account, new BigDecimal("100.00"));

        assertVoidRefused(invoiceUserApi.getInvoice(creditInvoiceId, callContext), ErrorCode.CAN_NOT_VOID_INVOICE_THAT_GENERATED_USED_CREDIT);
    }

    @Test(groups = "slow")
    public void testVoidUnpaidCommittedInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice invoice = createCommittedCharge(account, new BigDecimal("100.00"));

        if (immutableMode()) {
            assertVoidRefused(invoice, null);
        } else {
            invoiceUserApi.voidInvoice(invoice.getId(), callContext);
            Assert.assertEquals(invoiceUserApi.getInvoice(invoice.getId(), callContext).getStatus(), InvoiceStatus.VOID);
        }
    }

    @Test(groups = "slow")
    public void testVoidDraftInvoiceIsAccepted() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100.00"), accountCurrency, null);
        final UUID draftId = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), false, null, callContext).get(0).getInvoiceId();
        Assert.assertEquals(invoiceUserApi.getInvoice(draftId, callContext).getStatus(), InvoiceStatus.DRAFT);

        invoiceUserApi.voidInvoice(draftId, callContext);

        Assert.assertEquals(invoiceUserApi.getInvoice(draftId, callContext).getStatus(), InvoiceStatus.VOID);
    }

    private Invoice createCommittedCharge(final Account account, final BigDecimal amount) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), amount, accountCurrency, null);
        final UUID invoiceId = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), true, null, callContext).get(0).getInvoiceId();
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        Assert.assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        return invoice;
    }

    // In immutable mode every COMMITTED invoice gets 4034; otherwise the legacy business-specific code applies. The invoice is left untouched.
    private void assertVoidRefused(final Invoice invoice, final ErrorCode legacyCode) throws InvoiceApiException {
        final ErrorCode expected = immutableMode() ? ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE : legacyCode;
        try {
            invoiceUserApi.voidInvoice(invoice.getId(), callContext);
            Assert.fail("Expected the void to be refused with " + expected);
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), expected.getCode());
        }
        Assert.assertEquals(invoiceUserApi.getInvoice(invoice.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);
    }
}
