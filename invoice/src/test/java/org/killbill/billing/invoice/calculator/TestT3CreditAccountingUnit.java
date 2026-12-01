/*
 * Copyright 2020-2022 Equinix, Inc
 * Copyright 2014-2022 The Billing Project, LLC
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

package org.killbill.billing.invoice.calculator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.model.CreditBalanceAdjInvoiceItem;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

public class TestT3CreditAccountingUnit {

    @Test(groups = "fast")
    public void absentLedgerHasZeroCredit() {
        assertEquals(InvoiceCalculatorUtils.computeInvoiceAmountCredited(Currency.USD, null), new BigDecimal("0.00"));
    }

    @DataProvider(name = "ledgerStates")
    public Object[][] ledgerStates() {
        return new Object[][] {
            {"U07", new String[] {}, "0.00"},
            {"U08", new String[] {"100.00"}, "100.00"},
            {"U09", new String[] {"100.00", "-40.00"}, "60.00"},
            {"U10", new String[] {"100.00", "-40.00", "-60.00"}, "0.00"}
        };
    }

    @Test(groups = "fast", dataProvider = "ledgerStates")
    public void aggregatesGeneratedAndConsumedCredit(final String caseId, final String[] movements,
                                                     final String expected) {
        final UUID invoiceId = UUID.randomUUID();
        final UUID accountId = UUID.randomUUID();
        final LocalDate date = new LocalDate(2026, 1, 15);
        final List<InvoiceItem> items = new ArrayList<>();
        for (final String movement : movements) {
            items.add(new CreditBalanceAdjInvoiceItem(invoiceId, accountId, date, new BigDecimal(movement), Currency.USD));
        }
        assertEquals(InvoiceCalculatorUtils.computeInvoiceAmountCredited(Currency.USD, items),
                     new BigDecimal(expected), caseId);
        // A charge must not be counted as available credit, even when its value is positive.
        items.add(new ExternalChargeInvoiceItem(invoiceId, accountId, null, "charge", date, date,
                                                new BigDecimal("40.00"), Currency.USD, null));
        assertEquals(InvoiceCalculatorUtils.computeInvoiceAmountCredited(Currency.USD, items),
                     new BigDecimal(expected), caseId + " ignores charge");
    }
}
