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

package org.killbill.billing.jaxrs;

import java.math.BigDecimal;
import java.util.UUID;

import org.joda.time.DateTime;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.client.KillBillClientException;
import org.killbill.billing.client.model.InvoiceItems;
import org.killbill.billing.client.model.gen.Account;
import org.killbill.billing.client.model.gen.Invoice;
import org.killbill.billing.client.model.gen.InvoiceItem;
import org.killbill.billing.util.api.AuditLevel;
import org.killbill.billing.notification.plugin.api.ExtBusEventType;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.expectThrows;

public class TestT3CreditTransferSystem extends TestJaxrsBase {

    @Test(groups = "slow")
    public void consumesTransfersRejectsReplayAndSpendsThroughRest() throws Exception {
        clock.setTime(new DateTime("2026-01-15T12:00:00Z"));
        final Account parent = createAccount();
        final Account childInput = getAccount(parent.getAccountId());
        childInput.setIsPaymentDelegatedToParent(false);
        callbackServlet.pushExpectedEvent(ExtBusEventType.ACCOUNT_CREATION);
        final Account child = accountApi.createAccount(childInput, requestOptions);
        callbackServlet.assertListenerStatus();

        final InvoiceItem credit = new InvoiceItem();
        credit.setAccountId(child.getAccountId());
        credit.setAmount(new BigDecimal("100.00"));
        final InvoiceItems credits = new InvoiceItems();
        credits.add(credit);
        callbackServlet.pushExpectedEvent(ExtBusEventType.INVOICE_CREATION);
        creditApi.createCredits(credits, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        callbackServlet.assertListenerStatus();
        assertCredit(child.getAccountId(), "100.00");

        final Invoice childCharge = charge(child, "40.00");
        assertEquals(childCharge.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertCredit(child.getAccountId(), "60.00");
        assertCredit(parent.getAccountId(), "0.00");

        callbackServlet.pushExpectedEvents(ExtBusEventType.INVOICE_CREATION, ExtBusEventType.INVOICE_CREATION);
        accountApi.transferChildCreditToParent(child.getAccountId(), requestOptions);
        callbackServlet.assertListenerStatus();
        assertCredit(child.getAccountId(), "0.00");
        assertCredit(parent.getAccountId(), "60.00");
        final int childCount = invoiceCount(child.getAccountId());
        final int parentCount = invoiceCount(parent.getAccountId());
        final KillBillClientException error = expectThrows(KillBillClientException.class,
                () -> accountApi.transferChildCreditToParent(child.getAccountId(), requestOptions));
        assertNotNull(error.getBillingException());
        assertEquals(error.getBillingException().getCode(), Integer.valueOf(ErrorCode.CHILD_ACCOUNT_MISSING_CREDIT.getCode()));
        assertEquals(invoiceCount(child.getAccountId()), childCount);
        assertEquals(invoiceCount(parent.getAccountId()), parentCount);
        assertCredit(child.getAccountId(), "0.00");
        assertCredit(parent.getAccountId(), "60.00");

        final Invoice firstParentCharge = charge(parent, "25.00");
        assertEquals(firstParentCharge.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertCredit(parent.getAccountId(), "35.00");
        final Invoice secondParentCharge = charge(parent, "35.01");
        assertEquals(secondParentCharge.getBalance().compareTo(new BigDecimal("0.01")), 0);
        assertCredit(parent.getAccountId(), "0.00");
        assertCredit(child.getAccountId(), "0.00");
        final Account finalParent = accountApi.getAccount(parent.getAccountId(), true, true, AuditLevel.NONE, requestOptions);
        assertEquals(finalParent.getAccountBalance().compareTo(new BigDecimal("0.01")), 0);
    }

    private Invoice charge(final Account account, final String amount) throws Exception {
        final InvoiceItem charge = new InvoiceItem();
        charge.setAccountId(account.getAccountId());
        charge.setAmount(new BigDecimal(amount));
        charge.setCurrency(account.getCurrency());
        charge.setDescription("T3 credit consumption");
        charge.setStartDate(toJavaLocalDate(clock.getUTCToday()));
        charge.setEndDate(toJavaLocalDate(clock.getUTCToday()));
        final InvoiceItems items = new InvoiceItems();
        items.add(charge);
        callbackServlet.pushExpectedEvent(ExtBusEventType.INVOICE_CREATION);
        final InvoiceItems created = invoiceApi.createExternalCharges(account.getAccountId(), items,
                toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        callbackServlet.assertListenerStatus();
        assertEquals(created.size(), 1);
        return invoiceApi.getInvoice(created.get(0).getInvoiceId(), false, AuditLevel.NONE, requestOptions);
    }

    private void assertCredit(final UUID accountId, final String expected) throws Exception {
        final Account account = accountApi.getAccount(accountId, true, true, AuditLevel.NONE, requestOptions);
        assertEquals(account.getAccountCBA().compareTo(new BigDecimal(expected)), 0);
    }

    private int invoiceCount(final UUID accountId) throws Exception {
        return accountApi.getInvoicesForAccount(accountId, null, null, null, requestOptions).size();
    }
}
