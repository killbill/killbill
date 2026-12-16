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

package org.killbill.billing.events;

import java.util.List;
import java.util.UUID;

/**
 * Explicit statement that an invoice is a correction of one or more COMMITTED invoices.
 * The intent is carried by this event, not inferred from the content of the invoices.
 */
public interface InvoiceCorrectionInternalEvent extends InvoiceInternalEvent {

    UUID getCorrectionInvoiceId();

    List<UUID> getOriginalInvoiceIds();

    boolean isImmutableMode();
}
