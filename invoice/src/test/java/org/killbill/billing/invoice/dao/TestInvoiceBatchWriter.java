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
import java.util.List;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.customfield.CustomFieldInternalApi;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class TestInvoiceBatchWriter {

    private static final LocalDate DATE = new LocalDate(2026, 1, 1);
    private final UUID accountId = UUID.randomUUID();
    private final InternalCallContext context = mock(InternalCallContext.class);
    private final InvoiceBatchWriter writer = new InvoiceBatchWriter(mock(CustomFieldInternalApi.class), new InvoiceItemWriter());

    @Test(groups = "fast")
    public void testWithInvoiceGroup() throws Exception {
        final EntitySqlDaoWrapperFactory transaction = mock(EntitySqlDaoWrapperFactory.class);
        final InvoiceSqlDao invoices = mock(InvoiceSqlDao.class);
        when(transaction.become(InvoiceSqlDao.class)).thenReturn(invoices);
        final InvoiceModelDao first = invoiceWithCharge(new BigDecimal("15.00"));
        final InvoiceModelDao second = invoiceWithCharge(new BigDecimal("17.00"));
        final InvoiceBatch batch = new InvoiceBatch(transaction, List.of(first, second), new ExistingInvoiceMetadata(List.of()));

        writer.writeInvoice(transaction, batch, first, null, context);
        writer.writeInvoice(transaction, batch, second, null, context);

        verify(invoices).create(first, context);
        verify(invoices).create(second, context);
        Assert.assertEquals(first.getGrpId(), first.getId());
        Assert.assertEquals(second.getGrpId(), first.getId());
    }

    @Test(groups = "fast")
    public void testShellInvoiceLeavesTheItemOwnerToBeChecked() throws Exception {
        final EntitySqlDaoWrapperFactory transaction = mock(EntitySqlDaoWrapperFactory.class);
        final InvoiceSqlDao invoices = mock(InvoiceSqlDao.class);
        when(transaction.become(InvoiceSqlDao.class)).thenReturn(invoices);
        final InvoiceModelDao owner = invoiceWithCharge(BigDecimal.TEN);
        final InvoiceModelDao shell = new InvoiceModelDao(accountId, DATE, DATE, Currency.USD, false);
        shell.addInvoiceItem(charge(owner.getId(), BigDecimal.ONE));
        final InvoiceBatch batch = new InvoiceBatch(transaction, List.of(shell), new ExistingInvoiceMetadata(List.of()));
        when(invoices.getById(owner.getId().toString(), context)).thenReturn(owner);

        writer.writeInvoice(transaction, batch, shell, null, context);
        writer.verifyReferencedInvoicesExist(transaction, batch, context);

        verify(invoices).getById(owner.getId().toString(), context);
        Mockito.verifyNoMoreInteractions(invoices);
        Assert.assertFalse(batch.isCreated(shell.getId()));
    }

    @Test(groups = "fast")
    public void testClassifyExistingChargeAmountChange() {
        final DefaultInvoice original = new DefaultInvoice(accountId, DATE, DATE, Currency.USD);
        final ExternalChargeInvoiceItem charge = new ExternalChargeInvoiceItem(original.getId(), accountId, null, "charge", DATE, null,
                                                                              new BigDecimal("5.00"), Currency.USD, null);
        original.addInvoiceItem(charge);
        final InvoiceModelDao changed = new InvoiceModelDao(original);
        final InvoiceItemModelDao replacement = new InvoiceItemModelDao(new ExternalChargeInvoiceItem(charge.getId(), null, original.getId(), accountId, null,
                                                                                                      "charge", DATE, null, new BigDecimal("2.00"), Currency.USD, null));
        changed.addInvoiceItem(replacement);
        final InvoiceBatch batch = new InvoiceBatch(mock(EntitySqlDaoWrapperFactory.class), List.of(changed), new ExistingInvoiceMetadata(List.of(original)));

        Assert.assertNull(writer.classifyItem(batch, new InvoiceItemModelDao(charge), context));
        Assert.assertEquals(writer.classifyItem(batch, replacement, context), WriteKind.UPDATE_ITEM_AMOUNT);
    }

    @Test(groups = "fast")
    public void testCrossInvoiceAdjustmentValidatesOriginalAndInsertsOnCorrection() throws Exception {
        final EntitySqlDaoWrapperFactory transaction = mock(EntitySqlDaoWrapperFactory.class);
        final InvoiceItemSqlDao items = mock(InvoiceItemSqlDao.class);
        when(transaction.become(InvoiceItemSqlDao.class)).thenReturn(items);
        final InvoiceItemModelDao original = charge(UUID.randomUUID(), BigDecimal.TEN);
        when(items.getById(original.getId().toString(), context)).thenReturn(original);
        final InvoiceModelDao correction = new InvoiceModelDao(accountId, DATE, DATE, Currency.USD, false);
        final InvoiceItemModelDao adjustment = new InvoiceItemModelDao(new ItemAdjInvoiceItem(UUID.randomUUID(), null, correction.getId(), accountId,
                                                                                              DATE, "correction", new BigDecimal("-2.50"), Currency.USD, original.getId(), null));
        correction.addInvoiceItem(adjustment);
        final InvoiceBatch batch = new InvoiceBatch(transaction, List.of(correction), new ExistingInvoiceMetadata(List.of()));

        final WriteKind kind = writer.classifyItem(batch, adjustment, context);
        Assert.assertEquals(kind, WriteKind.ADD_ITEM);
        writer.writeItem(transaction, batch, adjustment, kind, context);
        Mockito.verifyNoInteractions(items);
        writer.insertNewItems(transaction, batch, context);

        final var writes = Mockito.inOrder(items);
        writes.verify(items).getById(original.getId().toString(), context);
        writes.verify(items).create(adjustment, context);
        Assert.assertEquals(adjustment.getInvoiceId(), correction.getId());
        Assert.assertEquals(adjustment.getLinkedItemId(), original.getId());
        Assert.assertEquals(adjustment.getAmount().compareTo(new BigDecimal("-2.50")), 0);
    }

    private InvoiceModelDao invoiceWithCharge(final BigDecimal amount) {
        final InvoiceModelDao invoice = new InvoiceModelDao(accountId, DATE, DATE, Currency.USD, false);
        invoice.addInvoiceItem(charge(invoice.getId(), amount));
        return invoice;
    }

    private InvoiceItemModelDao charge(final UUID invoiceId, final BigDecimal amount) {
        return new InvoiceItemModelDao(new ExternalChargeInvoiceItem(invoiceId, accountId, null, "charge", DATE, null, amount, Currency.USD, null));
    }
}
