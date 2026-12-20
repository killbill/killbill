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

import java.util.List;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestImmutabilityGuard {

    @Test(groups = "fast")
    public void testGuardDecisionTable() throws InvoiceApiException {
        final UUID accountId = UUID.randomUUID();
        final LocalDate today = new LocalDate(2026, 1, 1);
        final InvoiceModelDao committed = new InvoiceModelDao(accountId, today, today, Currency.USD, false, InvoiceStatus.COMMITTED);
        final InvoiceModelDao draft = new InvoiceModelDao(accountId, today, today, Currency.USD, false, InvoiceStatus.DRAFT);

        for (final WriteKind kind : List.of(WriteKind.ADD_ITEM, WriteKind.UPDATE_ITEM_AMOUNT)) {
            ImmutabilityGuard.assertWritable(null, kind, true);
            ImmutabilityGuard.assertWritable(draft, kind, true);
            ImmutabilityGuard.assertWritable(committed, kind, false);
            try {
                ImmutabilityGuard.assertWritable(committed, kind, true);
                Assert.fail("Expected " + kind + " to be refused on a committed invoice");
            } catch (final InvoiceApiException e) {
                Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
            }
        }
    }
}
