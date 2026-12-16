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
import java.util.Objects;
import java.util.UUID;

/**
 * Explicit identity of a correction invoice and of the invoices it corrects, with the immutable mode captured by the caller.
 */
public final class CorrectionDescriptor {

    private final UUID correctionInvoiceId;
    private final List<UUID> originalInvoiceIds;
    private final boolean immutableMode;

    public CorrectionDescriptor(final UUID correctionInvoiceId, final List<UUID> originalInvoiceIds, final boolean immutableMode) {
        this.correctionInvoiceId = Objects.requireNonNull(correctionInvoiceId, "correctionInvoiceId");
        this.originalInvoiceIds = List.copyOf(Objects.requireNonNull(originalInvoiceIds, "originalInvoiceIds"));
        if (this.originalInvoiceIds.isEmpty()) {
            throw new IllegalArgumentException("originalInvoiceIds must not be empty");
        }
        this.immutableMode = immutableMode;
    }

    public UUID getCorrectionInvoiceId() {
        return correctionInvoiceId;
    }

    public List<UUID> getOriginalInvoiceIds() {
        return originalInvoiceIds;
    }

    public boolean isImmutableMode() {
        return immutableMode;
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        final CorrectionDescriptor that = (CorrectionDescriptor) o;
        return immutableMode == that.immutableMode &&
               correctionInvoiceId.equals(that.correctionInvoiceId) &&
               originalInvoiceIds.equals(that.originalInvoiceIds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(correctionInvoiceId, originalInvoiceIds, immutableMode);
    }

    @Override
    public String toString() {
        return "CorrectionDescriptor{correctionInvoiceId=" + correctionInvoiceId +
               ", originalInvoiceIds=" + originalInvoiceIds +
               ", immutableMode=" + immutableMode + '}';
    }
}
