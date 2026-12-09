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

package org.killbill.billing.invoice.dao;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceApiHelper;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.util.cache.CacheControllerDispatcher;
import org.killbill.billing.util.entity.dao.EntitySqlDaoTransactionalJdbiWrapper;

import jakarta.inject.Inject;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

// IMP-023 (AD-065): adjustments validated against the item's original invoice and created on another (correction) invoice
public class TestCrossInvoiceAdjustmentValidation extends InvoiceTestSuiteWithEmbeddedDB {

    @Inject
    private CacheControllerDispatcher cacheControllerDispatcher;

    @Inject
    private InvoiceApiHelper invoiceApiHelper;

    private Account account;
    private InternalCallContext context;
    private LocalDate today;
    private EntitySqlDaoTransactionalJdbiWrapper transactionalSqlDao;

    @BeforeMethod(groups = "slow")
    public void setUp() throws Exception {
        if (hasFailed()) {
            return;
        }
        account = invoiceUtil.createAccount(callContext);
        context = internalCallContextFactory.createInternalCallContext(account.getId(), callContext);
        today = clock.getUTCToday();
        transactionalSqlDao = new EntitySqlDaoTransactionalJdbiWrapper(dbi, roDbi, clock, cacheControllerDispatcher, nonEntityDao, internalCallContextFactory);
    }

    @Test(groups = "slow")
    public void testDaoHelperCreatesAdjustmentOnTargetInvoice() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final UUID correctionInvoiceId = UUID.randomUUID();

        final InvoiceItemModelDao adjustment = transactionalSqlDao.execute(true, InvoiceApiException.class,
                                                                          factory -> invoiceDaoHelper.createAdjustmentItem(factory, originalInvoiceId, correctionInvoiceId, original.getId(), null, null, today, context));

        Assert.assertEquals(adjustment.getType(), InvoiceItemType.ITEM_ADJ);
        Assert.assertEquals(adjustment.getInvoiceId(), correctionInvoiceId);
        Assert.assertEquals(adjustment.getLinkedItemId(), original.getId());
        Assert.assertEquals(adjustment.getAccountId(), account.getId());
        Assert.assertEquals(adjustment.getAmount().compareTo(original.getAmount().negate()), 0);
    }

    @Test(groups = "slow")
    public void testDaoHelperLegacyOverloadCreatesAdjustmentOnOriginalInvoice() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final InvoiceItemModelDao adjustment = transactionalSqlDao.execute(true, InvoiceApiException.class,
                                                                          factory -> invoiceDaoHelper.createAdjustmentItem(factory, originalInvoiceId, original.getId(), null, null, today, context));

        Assert.assertEquals(adjustment.getInvoiceId(), originalInvoiceId);
        Assert.assertEquals(adjustment.getLinkedItemId(), original.getId());
    }

    @Test(groups = "slow")
    public void testDaoHelperRejectsItemNotBelongingToOriginalInvoice() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final UUID unrelatedInvoiceId = UUID.randomUUID();

        try {
            transactionalSqlDao.execute(true, InvoiceApiException.class,
                                        factory -> invoiceDaoHelper.createAdjustmentItem(factory, unrelatedInvoiceId, UUID.randomUUID(), original.getId(), null, null, today, context));
            Assert.fail("Item does not belong to the original invoice");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_INVALID_FOR_INVOICE_ITEM_ADJUSTMENT.getCode());
        }
    }

    @Test(groups = "slow")
    public void testCumulativeMaximumAcrossMultipleCorrectionInvoices() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final BigDecimal quarter = original.getAmount().divide(new BigDecimal("4"), 2, RoundingMode.HALF_UP);

        persistCorrection(original, quarter);
        persistCorrection(original, quarter);

        final BigDecimal remaining = original.getAmount().subtract(quarter.multiply(new BigDecimal("2")));
        try {
            adjust(original, remaining.add(new BigDecimal("0.01")));
            Assert.fail("Adjustments on two other invoices must count against the maximum");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_ADJUSTMENT_AMOUNT_INVALID.getCode());
        }

        // Null amount defaults to what is left across all invoices
        final InvoiceItem last = persistCorrection(original, null);
        Assert.assertEquals(last.getAmount().compareTo(remaining.negate()), 0);

        // Fully adjusted: nothing left to adjust on any invoice
        Assert.assertNull(createAdjustment(original, null, UUID.randomUUID()));
    }

    @Test(groups = "slow")
    public void testApiHelperLegacyOverloadCreatesAdjustmentOnOriginalInvoice() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final InvoiceItem adjustment = invoiceApiHelper.createAdjustmentItem(new DefaultInvoice(invoiceDao.getById(originalInvoiceId, context)), original.getId(), null, null, today, "adj", null, context);

        Assert.assertEquals(adjustment.getInvoiceId(), originalInvoiceId);
        Assert.assertEquals(adjustment.getLinkedItemId(), original.getId());
    }

    private InvoiceItem adjust(final InvoiceItemModelDao original, final BigDecimal positiveAmount) throws InvoiceApiException {
        return createAdjustment(original, positiveAmount, UUID.randomUUID());
    }

    private InvoiceItem createAdjustment(final InvoiceItemModelDao original, final BigDecimal positiveAmount, final UUID correctionInvoiceId) throws InvoiceApiException {
        final DefaultInvoice originalInvoice = new DefaultInvoice(invoiceDao.getById(original.getInvoiceId(), context));
        return invoiceApiHelper.createAdjustmentItem(originalInvoice, correctionInvoiceId, original.getId(), positiveAmount, null, today, "correction", null, context);
    }

    private InvoiceItem persistCorrection(final InvoiceItemModelDao original, final BigDecimal positiveAmount) throws InvoiceApiException {
        final DefaultInvoice correction = new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED);
        final InvoiceItem adjustment = createAdjustment(original, positiveAmount, correction.getId());
        Assert.assertEquals(adjustment.getInvoiceId(), correction.getId());
        Assert.assertEquals(adjustment.getLinkedItemId(), original.getId());

        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adjustment));
        invoiceDao.createInvoices(List.of(model), null, Collections.emptySet(), null, null, true, context);
        return adjustment;
    }

    private InvoiceItemModelDao firstRecurring(final UUID invoiceId) throws InvoiceApiException {
        return invoiceDao.getById(invoiceId, context).getInvoiceItems().stream()
                         .filter(i -> i.getType() == InvoiceItemType.RECURRING)
                         .findFirst().orElseThrow();
    }
}
