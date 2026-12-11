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

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.callcontext.InternalTenantContext;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItemType;

import jakarta.inject.Inject;

/**
 * Read-only resolution of the correction relationship (issue #2332, AD-008, AD-021, AD-033).
 * <p>
 * The relationship is derived from the existing {@code linked_item_id} of ITEM_ADJ items: an invoice is a structural
 * correction of another invoice when it holds an ITEM_ADJ linked to an item owned by that other invoice.
 * It does not prove correction intent (a legacy ITEM_ADJ on a DRAFT invoice is not distinguishable by structure alone),
 * and it must not be used as an event trigger; it is meant for validation and reconciliation only.
 */
public class InvoiceCorrectionLookup {

    private final InvoiceDao invoiceDao;

    @Inject
    public InvoiceCorrectionLookup(final InvoiceDao invoiceDao) {
        this.invoiceDao = invoiceDao;
    }

    public boolean isCorrectionOf(final UUID candidateInvoiceId, final UUID originalInvoiceId, final InternalTenantContext context) throws InvoiceApiException {
        return getOriginalInvoiceIds(candidateInvoiceId, context).contains(originalInvoiceId);
    }

    /**
     * @return the ids of the other invoices owning the items adjusted by ITEM_ADJ items of the candidate invoice
     */
    public Set<UUID> getOriginalInvoiceIds(final UUID candidateInvoiceId, final InternalTenantContext context) throws InvoiceApiException {
        final InvoiceModelDao candidate = invoiceDao.getById(candidateInvoiceId, context);
        if (candidate == null) {
            throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, candidateInvoiceId);
        }
        final Set<UUID> originalInvoiceIds = new LinkedHashSet<>();
        for (final InvoiceItemModelDao item : candidate.getInvoiceItems()) {
            if (item.getType() != InvoiceItemType.ITEM_ADJ || item.getLinkedItemId() == null) {
                continue;
            }
            try {
                final InvoiceModelDao owner = invoiceDao.getByInvoiceItem(item.getLinkedItemId(), context);
                if (owner != null && !candidateInvoiceId.equals(owner.getId())) {
                    originalInvoiceIds.add(owner.getId());
                }
            } catch (final InvoiceApiException e) {
                if (e.getCode() != ErrorCode.INVOICE_ITEM_NOT_FOUND.getCode()) {
                    throw e;
                }
            }
        }
        return originalInvoiceIds;
    }
}
