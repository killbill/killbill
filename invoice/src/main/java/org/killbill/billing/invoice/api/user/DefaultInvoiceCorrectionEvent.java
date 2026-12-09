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

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.killbill.billing.events.BusEventBase;
import org.killbill.billing.events.InvoiceCorrectionInternalEvent;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

public class DefaultInvoiceCorrectionEvent extends BusEventBase implements InvoiceCorrectionInternalEvent {

    private final UUID correctionInvoiceId;
    private final List<UUID> originalInvoiceIds;
    private final UUID accountId;
    private final boolean immutableMode;

    @JsonCreator
    public DefaultInvoiceCorrectionEvent(@JsonProperty("correctionInvoiceId") final UUID correctionInvoiceId,
                                         @JsonProperty("originalInvoiceIds") final List<UUID> originalInvoiceIds,
                                         @JsonProperty("accountId") final UUID accountId,
                                         @JsonProperty("immutableMode") final boolean immutableMode,
                                         @JsonProperty("searchKey1") final Long searchKey1,
                                         @JsonProperty("searchKey2") final Long searchKey2,
                                         @JsonProperty("userToken") final UUID userToken) {
        super(searchKey1, searchKey2, userToken);
        this.correctionInvoiceId = correctionInvoiceId;
        this.originalInvoiceIds = originalInvoiceIds == null ? List.of() : List.copyOf(originalInvoiceIds);
        this.accountId = accountId;
        this.immutableMode = immutableMode;
    }

    @Override
    public UUID getCorrectionInvoiceId() {
        return correctionInvoiceId;
    }

    @Override
    public List<UUID> getOriginalInvoiceIds() {
        return originalInvoiceIds;
    }

    @Override
    public UUID getAccountId() {
        return accountId;
    }

    @Override
    public boolean isImmutableMode() {
        return immutableMode;
    }

    @JsonIgnore
    @Override
    public BusInternalEventType getBusEventType() {
        return BusInternalEventType.INVOICE_CORRECTION;
    }

    @Override
    public String toString() {
        return "DefaultInvoiceCorrectionEvent{correctionInvoiceId=" + correctionInvoiceId +
               ", originalInvoiceIds=" + originalInvoiceIds +
               ", accountId=" + accountId +
               ", immutableMode=" + immutableMode + '}';
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        final DefaultInvoiceCorrectionEvent that = (DefaultInvoiceCorrectionEvent) o;
        return immutableMode == that.immutableMode &&
               Objects.equals(correctionInvoiceId, that.correctionInvoiceId) &&
               Objects.equals(originalInvoiceIds, that.originalInvoiceIds) &&
               Objects.equals(accountId, that.accountId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(correctionInvoiceId, originalInvoiceIds, accountId, immutableMode);
    }
}
