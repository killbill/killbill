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
import java.util.Set;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class TestCBALogicWrapper {

    @Test(groups = "fast")
    public void testCorrectionSettlementReturnsOnlyOriginalForAdjustmentNotification() throws Exception {
        final UUID accountId = UUID.randomUUID();
        final UUID originalId = UUID.randomUUID();
        final LocalDate date = new LocalDate(2026, 1, 1);
        final InvoiceModelDao correction = new InvoiceModelDao(accountId, date, date, Currency.USD, false);
        final CBADao cbaDao = mock(CBADao.class);
        final InvoiceEventNotifier notifier = mock(InvoiceEventNotifier.class);
        final InternalCallContext context = mock(InternalCallContext.class);
        final EntitySqlDaoWrapperFactory transaction = mock(EntitySqlDaoWrapperFactory.class);
        final CBALogicWrapper wrapper = new CBALogicWrapper(cbaDao, notifier, accountId, List.of(), List.of(), context, transaction);

        // Credit is generated on the correction and consumed on the original.
        when(cbaDao.doCBAComplexityFromTransaction(List.of(correction), List.of(), List.of(), transaction, context))
                .thenReturn(Set.of(correction.getId(), originalId));

        final Set<UUID> adjusted = wrapper.runCBALogic(Set.of(), Set.of(correction.getId()), List.of(correction));

        Assert.assertEquals(adjusted, Set.of(originalId));
        // The transaction owner publishes the adjustment events.
        verifyNoInteractions(notifier);
    }
}
