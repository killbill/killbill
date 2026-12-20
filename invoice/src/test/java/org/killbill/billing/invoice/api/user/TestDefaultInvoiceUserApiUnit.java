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
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.AccountInternalApi;
import org.killbill.billing.account.api.ImmutableAccountData;
import org.killbill.billing.callcontext.InternalTenantContext;
import org.killbill.billing.catalog.api.CatalogInternalApi;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteNoDB;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceApiHelper;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.api.WithAccountLock;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Issue #2332 point 4: target invoice selection and accepted TAX items of insertTaxItems (preparation step only, plugins and persistence are mocked)
public class TestDefaultInvoiceUserApiUnit extends InvoiceTestSuiteNoDB {

    private static final LocalDate TODAY = new LocalDate(2026, 1, 15);

    private InvoiceDao dao;
    private InvoiceApiHelper invoiceApiHelper;
    private InternalCallContextFactory contextFactory;
    private CallContext context;
    private UUID accountId;
    private DefaultInvoiceUserApi userApi;

    @BeforeMethod(groups = "fast")
    public void setUpMocks() throws Exception {
        dao = mock(InvoiceDao.class);
        invoiceApiHelper = mock(InvoiceApiHelper.class);
        contextFactory = mock(InternalCallContextFactory.class);
        context = mock(CallContext.class);
        accountId = UUID.randomUUID();

        final InternalTenantContext tenantContext = mock(InternalTenantContext.class);
        when(tenantContext.toLocalDate(any())).thenReturn(TODAY);
        when(context.getCreatedDate()).thenReturn(new DateTime(2026, 1, 15, 0, 0));
        when(contextFactory.createInternalTenantContext(accountId, context)).thenReturn(tenantContext);
        when(contextFactory.createInternalTenantContext(any(UUID.class), eq(ObjectType.INVOICE), eq(context))).thenReturn(tenantContext);

        final ImmutableAccountData accountData = mock(ImmutableAccountData.class);
        when(accountData.getCurrency()).thenReturn(Currency.USD);
        final AccountInternalApi accountApi = mock(AccountInternalApi.class);
        when(accountApi.getImmutableAccountDataById(accountId, tenantContext)).thenReturn(accountData);

        userApi = new DefaultInvoiceUserApi(dao, null, null, accountApi, null, null, invoiceApiHelper, null, mock(CatalogInternalApi.class), contextFactory);
    }

    @Test(groups = "fast")
    public void testTaxItemsWithoutInvoiceIdGoOnOneNewInvoice() throws Exception {
        final UUID linkedItemId = UUID.randomUUID();
        final List<DefaultInvoice> invoices = prepare(true, taxItem(null, linkedItemId), taxItem(null, null));

        Assert.assertEquals(invoices.size(), 1);
        final DefaultInvoice newInvoice = invoices.get(0);
        Assert.assertEquals(newInvoice.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(newInvoice.getAccountId(), accountId);
        Assert.assertEquals(newInvoice.getInvoiceItems().size(), 2);
        for (final InvoiceItem item : newInvoice.getInvoiceItems()) {
            Assert.assertEquals(item.getInvoiceItemType(), InvoiceItemType.TAX);
            Assert.assertEquals(item.getInvoiceId(), newInvoice.getId());
        }
        Assert.assertEquals(newInvoice.getInvoiceItems().get(0).getLinkedItemId(), linkedItemId);
        Mockito.verifyNoInteractions(dao);
    }

    @Test(groups = "fast")
    public void testTaxItemsWithoutInvoiceIdAndNoAutoCommitGoOnNewDraftInvoice() throws Exception {
        final List<DefaultInvoice> invoices = prepare(false, taxItem(null, null));

        Assert.assertEquals(invoices.size(), 1);
        Assert.assertEquals(invoices.get(0).getStatus(), InvoiceStatus.DRAFT);
    }

    @Test(groups = "fast")
    public void testTaxItemTargetingCommittedInvoiceIsRefused() throws Exception {
        final UUID committedInvoiceId = existingInvoice(InvoiceStatus.COMMITTED);

        try {
            prepare(true, taxItem(committedInvoiceId, null));
            Assert.fail("Should fail to add a TAX item on a COMMITTED invoice");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
            Assert.assertTrue(e.getMessage().contains(committedInvoiceId.toString()), e.getMessage());
        }
    }

    @Test(groups = "fast")
    public void testTaxItemTargetingDraftInvoiceIsAddedToIt() throws Exception {
        final UUID draftInvoiceId = existingInvoice(InvoiceStatus.DRAFT);

        final List<DefaultInvoice> invoices = prepare(true, taxItem(draftInvoiceId, null));

        Assert.assertEquals(invoices.size(), 1);
        Assert.assertEquals(invoices.get(0).getId(), draftInvoiceId);
        Assert.assertEquals(invoices.get(0).getInvoiceItems().size(), 1);
        Assert.assertEquals(invoices.get(0).getInvoiceItems().get(0).getInvoiceId(), draftInvoiceId);
    }

    @Test(groups = "fast")
    public void testNegativeTaxItemIsAccepted() throws Exception {
        final UUID linkedItemId = UUID.randomUUID();
        final List<DefaultInvoice> invoices = prepare(true, taxItem(null, linkedItemId, new BigDecimal("-1")));

        final InvoiceItem item = invoices.get(0).getInvoiceItems().get(0);
        Assert.assertEquals(item.getAmount().compareTo(new BigDecimal("-1")), 0);
        Assert.assertEquals(item.getLinkedItemId(), linkedItemId);
    }

    private InvoiceItem taxItem(final UUID invoiceId, final UUID linkedItemId) {
        return taxItem(invoiceId, linkedItemId, BigDecimal.ONE);
    }

    private InvoiceItem taxItem(final UUID invoiceId, final UUID linkedItemId, final BigDecimal amount) {
        return new TaxInvoiceItem(null, invoiceId, accountId, null, "VAT", TODAY, amount, Currency.USD, linkedItemId);
    }

    private UUID existingInvoice(final InvoiceStatus status) throws InvoiceApiException {
        final InvoiceModelDao invoice = new InvoiceModelDao(accountId, TODAY, TODAY, Currency.USD, false, status);
        when(dao.getById(eq(invoice.getId()), any(InternalTenantContext.class))).thenReturn(invoice);
        return invoice.getId();
    }

    // Runs insertTaxItems with persistence mocked, then the captured preparation step that selects the target invoices
    private List<DefaultInvoice> prepare(final boolean autoCommit, final InvoiceItem... taxItems) throws InvoiceApiException {
        userApi.insertTaxItems(accountId, TODAY, List.of(taxItems), autoCommit, Collections.emptyList(), context);

        final ArgumentCaptor<WithAccountLock> withAccountLock = ArgumentCaptor.forClass(WithAccountLock.class);
        Mockito.verify(invoiceApiHelper).dispatchToInvoicePluginsAndInsertItems(eq(accountId), eq(false), withAccountLock.capture(), any(), anyBoolean(), eq(context));
        return StreamSupport.stream(withAccountLock.getValue().prepareInvoices().spliterator(), false).collect(Collectors.toList());
    }
}
