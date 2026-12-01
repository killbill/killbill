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

package org.killbill.billing.invoice.api.user;

import java.math.BigDecimal;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountInternalApi;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.callcontext.InternalTenantContext;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.callcontext.TenantContext;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.expectThrows;

public class TestT3CreditTransferUnit {

    @DataProvider(name = "creditPartitions")
    public Object[][] creditPartitions() {
        return new Object[][] {
            {"U01", null, false},
            {"U02", "-0.01", false},
            {"U03", "0.00", false},
            {"U04", "0.01", true},
            {"U05", "60.00", true}
        };
    }

    @Test(groups = "fast", dataProvider = "creditPartitions")
    public void transfersOnlyPositiveAvailableCredit(final String caseId, final String available,
                                                     final boolean permitted) throws Exception {
        final UUID childId = UUID.randomUUID();
        final Account child = mock(Account.class);
        when(child.getParentAccountId()).thenReturn(UUID.randomUUID());
        final InvoiceDao dao = mock(InvoiceDao.class);
        final AccountInternalApi accounts = mock(AccountInternalApi.class);
        final InternalCallContextFactory contexts = mock(InternalCallContextFactory.class);
        final InternalCallContext internal = mock(InternalCallContext.class);
        final CallContext context = mock(CallContext.class);
        when(contexts.createInternalCallContext(eq(childId), eq(ObjectType.ACCOUNT), any(CallContext.class))).thenReturn(internal);
        when(contexts.createInternalTenantContext(eq(childId), any(TenantContext.class))).thenReturn(internal);
        when(accounts.getAccountById(childId, internal)).thenReturn(child);
        when(dao.getAccountCBA(eq(childId), any(InternalTenantContext.class)))
                .thenReturn(available == null ? null : new BigDecimal(available));
        // Unused collaborators are dummies. The API's decision is the real production code.
        final DefaultInvoiceUserApi api = new DefaultInvoiceUserApi(dao, null, accounts, null, null, null, null, null, contexts);
        if (permitted) {
            api.transferChildCreditToParent(childId, context);
            verify(dao).transferChildCreditToParent(child, internal);
        } else {
            final InvoiceApiException error = expectThrows(InvoiceApiException.class,
                    () -> api.transferChildCreditToParent(childId, context));
            assertEquals(error.getCode(), ErrorCode.CHILD_ACCOUNT_MISSING_CREDIT.getCode(), caseId);
            verify(dao, never()).transferChildCreditToParent(any(), any());
        }
    }

    @Test(groups = "fast")
    public void missingParentRejectsBeforeReadingCredit() throws Exception {
        final UUID childId = UUID.randomUUID();
        final Account child = mock(Account.class);
        final InvoiceDao dao = mock(InvoiceDao.class);
        final AccountInternalApi accounts = mock(AccountInternalApi.class);
        final InternalCallContextFactory contexts = mock(InternalCallContextFactory.class);
        final InternalCallContext internal = mock(InternalCallContext.class);
        final CallContext context = mock(CallContext.class);
        when(contexts.createInternalCallContext(eq(childId), eq(ObjectType.ACCOUNT), any(CallContext.class))).thenReturn(internal);
        when(accounts.getAccountById(childId, internal)).thenReturn(child);
        final DefaultInvoiceUserApi api = new DefaultInvoiceUserApi(dao, null, accounts, null, null, null, null, null, contexts);
        final InvoiceApiException error = expectThrows(InvoiceApiException.class,
                () -> api.transferChildCreditToParent(childId, context));
        assertEquals(error.getCode(), ErrorCode.ACCOUNT_DOES_NOT_HAVE_PARENT_ACCOUNT.getCode());
        verifyNoInteractions(dao);
    }
}
