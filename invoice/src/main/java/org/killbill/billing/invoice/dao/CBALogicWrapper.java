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

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.entity.EntityPersistenceException;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.killbill.billing.util.tag.Tag;
import org.killbill.commons.utils.collect.Sets;

/**
 * Runs the CBA logic within the caller's transaction. The runCBALogicWithNotificationEvents methods also post an (untagged) adjustment event
 * for each modified invoice; runCBALogic returns the modified invoices and lets the caller post the events. One instance per use.
 * <p>
 * Moved from the private inner class {@code CBALogicWrapper} of {@link DefaultInvoiceDao} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1634-L1686">original source</a>),
 * which was removed so that the immutable creation service can share it. The runCBALogicWithNotificationEvents overloads and
 * the runCBALogicWith* helpers are unchanged, except that the DAO's event method is now {@link InvoiceEventNotifier}'s.
 * #2332 had tagged these events with the correction invoice id (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1851-L1915">checkpoint</a>); that tagging moved to
 * the caller, through {@link #runCBALogic}.
 */
class CBALogicWrapper {

    private final CBADao cbaDao;
    private final InvoiceEventNotifier invoiceEventNotifier;
    private final UUID accountId;
    private final List<CustomField> invoiceCustomFields;
    private final List<Tag> invoicesTags;
    private final InternalCallContext context;
    private final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory;

    CBALogicWrapper(final CBADao cbaDao,
                    final InvoiceEventNotifier invoiceEventNotifier,
                    final UUID accountId,
                    final List<CustomField> invoiceCustomFields,
                    final List<Tag> invoicesTags,
                    final InternalCallContext context,
                    final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory) {
        this.cbaDao = cbaDao;
        this.invoiceEventNotifier = invoiceEventNotifier;
        this.accountId = accountId;
        this.invoiceCustomFields = invoiceCustomFields;
        this.invoicesTags = invoicesTags;
        this.context = context;
        this.entitySqlDaoWrapperFactory = entitySqlDaoWrapperFactory;
    }

    void runCBALogicWithNotificationEvents(final Set<UUID> allInvoiceIds) throws EntityPersistenceException, InvoiceApiException {
        runCBALogicWithNotificationEventsInternal(Collections.emptySet(), Collections.emptySet(), runCBALogicWithInvoiceIds(allInvoiceIds));
    }

    void runCBALogicWithNotificationEvents(final Set<UUID> initSet, final Set<UUID> excludedSet, final Set<UUID> allInvoiceIds) throws EntityPersistenceException, InvoiceApiException {
        runCBALogicWithNotificationEventsInternal(initSet, excludedSet, runCBALogicWithInvoiceIds(allInvoiceIds));
    }

    void runCBALogicWithNotificationEvents(final List<InvoiceModelDao> invoices) throws EntityPersistenceException, InvoiceApiException {
        runCBALogicWithNotificationEvents(Collections.emptySet(), Collections.emptySet(), invoices);
    }

    void runCBALogicWithNotificationEvents(final Set<UUID> initSet, final Set<UUID> excludedSet, final List<InvoiceModelDao> invoices) throws EntityPersistenceException, InvoiceApiException {
        runCBALogicWithNotificationEventsInternal(initSet, excludedSet, runCBALogicWithInvoices(invoices));
    }

    /**
     * Runs the CBA logic without posting any event. New: the original computation of the modified invoices
     * ({@code runCBALogicWithNotificationEventsInternal(...)}), returned so that the immutable creation service can tag the
     * adjustment events with the correction invoice id.
     *
     * @return the invoices modified by this call: (initSet + invoices modified by the CBA logic) - excludedSet
     */
    Set<UUID> runCBALogic(final Set<UUID> initSet, final Set<UUID> excludedSet, final Set<UUID> allInvoiceIds) throws EntityPersistenceException, InvoiceApiException {
        return modifiedInvoiceIds(initSet, excludedSet, runCBALogicWithInvoiceIds(allInvoiceIds));
    }

    /**
     * Same as {@link #runCBALogic(Set, Set, Set)}, with invoices that need not be reloaded.
     */
    Set<UUID> runCBALogic(final Set<UUID> initSet, final Set<UUID> excludedSet, final List<InvoiceModelDao> invoices) throws EntityPersistenceException, InvoiceApiException {
        return modifiedInvoiceIds(initSet, excludedSet, runCBALogicWithInvoices(invoices));
    }

    private void runCBALogicWithNotificationEventsInternal(final Set<UUID> initSet, final Set<UUID> excludedSet, final Set<UUID> resCbaInvoiceIds) {
        for (UUID id : modifiedInvoiceIds(initSet, excludedSet, resCbaInvoiceIds)) {
            invoiceEventNotifier.notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, id, accountId, context.getUserToken(), context);
        }
    }

    // Split out, unchanged, of the original runCBALogicWithNotificationEventsInternal(...) so that runCBALogic can share it
    private static Set<UUID> modifiedInvoiceIds(final Set<UUID> initSet, final Set<UUID> excludedSet, final Set<UUID> resCbaInvoiceIds) {
        final Set<UUID> candidateModifiedInvoiceIds = new HashSet<>(initSet);
        candidateModifiedInvoiceIds.addAll(resCbaInvoiceIds);
        return Sets.difference(candidateModifiedInvoiceIds, excludedSet);
    }

    private Set<UUID> runCBALogicWithInvoices(final List<InvoiceModelDao> invoices) throws EntityPersistenceException, InvoiceApiException {
        return cbaDao.doCBAComplexityFromTransaction(invoices, invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context);
    }

    private Set<UUID> runCBALogicWithInvoiceIds(final Set<UUID> allInvoiceIds) throws EntityPersistenceException, InvoiceApiException {
        return cbaDao.doCBAComplexityFromTransaction(allInvoiceIds, invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context);
    }
}
