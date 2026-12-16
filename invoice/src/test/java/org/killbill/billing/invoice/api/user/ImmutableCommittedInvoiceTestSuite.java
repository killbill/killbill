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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.platform.api.KillbillConfigSource;

// Issue #2332: user API tests running with the immutable committed invoices flag turned on for the whole tenant
public abstract class ImmutableCommittedInvoiceTestSuite extends InvoiceTestSuiteWithEmbeddedDB {

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        return getConfigSource(null, allExtraProperties);
    }

    protected Invoice createExternalChargeInvoice(final Account account, final BigDecimal amount, final boolean autoCommit) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), amount, accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), autoCommit, null, callContext);
        return invoiceUserApi.getInvoice(items.get(0).getInvoiceId(), callContext);
    }
}
