/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
*/
package org.apache.ofbiz.product.facility.cyclecount

import org.apache.ofbiz.entity.Delegator
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator
import org.apache.ofbiz.entity.util.EntityListIterator
import org.apache.ofbiz.entity.util.EntityQuery

/**
 * Helper methods of the Cycle Count. The search behind adding inventory to a count is shared by the Add Items screen and the
 * service that adds the items, so that what the screen offers is exactly what the service accepts.
 *
 * Only non-serialized inventory of the count's facility is searched, by product, location (or its zone), container, lot,
 * serial number and the range of dates it was received. Only inventory that can be counted is returned: inventory that is
 * already in an open count, has no location or one the facility does not have, or has no stock on hand is left out.
 */
final class InventoryCountWorker {

    /** The part of the criteria that names a place in the warehouse and is matched on the facility's locations. */
    static final List<String> ZONE_FIELDS = ['areaId', 'aisleId', 'sectionId', 'levelId', 'positionId']
    /** Upper bound on the matches listed, so that a broad search stays responsive. */
    static final int MAX_MATCHES = 1000

    private static final List<String> COUNTER_ROLES = ['WORKER', 'STOCKER', 'PICKER', 'PACKER']

    /**
     * Find the inventory in a facility that matches the criteria and can be counted.
     * The receivedFrom and receivedThru criteria are Timestamps, already converted by the caller.
     * A set passed as unknownLocations receives the locations of matching stock that the facility does not have.
     * @return one Map per inventory item with its fields and its location's zone, in the order of the locations
     */
    static List<Map> findCandidates(Delegator delegator, String facilityId, Map criteria, Set<String> unknownLocations = null) {
        List<EntityCondition> conditions = [
                EntityCondition.makeCondition('facilityId', EntityOperator.EQUALS, facilityId),
                EntityCondition.makeCondition('inventoryItemTypeId', EntityOperator.EQUALS, 'NON_SERIAL_INV_ITEM')]
        ['productId', 'locationSeqId', 'containerId', 'lotId', 'serialNumber'].each { String criterion ->
            if (criteria[criterion]) {
                conditions << EntityCondition.makeCondition(criterion, EntityOperator.EQUALS, criteria[criterion])
            }
        }
        // The date the inventory was received is searched as a range, either end of which can be left open.
        if (criteria.receivedFrom) {
            conditions << EntityCondition.makeCondition('datetimeReceived', EntityOperator.GREATER_THAN_EQUAL_TO, criteria.receivedFrom)
        }
        if (criteria.receivedThru) {
            conditions << EntityCondition.makeCondition('datetimeReceived', EntityOperator.LESS_THAN_EQUAL_TO, criteria.receivedThru)
        }
        // Area, aisle, section, level and position narrow the facility's locations the way Find Facility Location does, and
        // the inventory found is what sits in those locations. The view joins each inventory item to its location and product,
        // so the zone is a plain condition and nothing is looked up row by row or by a long list of locations.
        ZONE_FIELDS.each { String field ->
            if (criteria[field]) {
                conditions << EntityCondition.makeCondition(field, EntityOperator.EQUALS, criteria[field])
            }
        }
        // What cannot be counted for lack of stock or location is left out by the query, so that it never fills up the matches.
        conditions << EntityCondition.makeCondition('quantityOnHandTotal', EntityOperator.GREATER_THAN, BigDecimal.ZERO)
        conditions << EntityCondition.makeCondition('locationSeqId', EntityOperator.NOT_EQUAL, null)
        // Stock in an open count can only be told apart afterwards, so matches are read in batches until enough remain.
        List<Map> candidates = []
        EntityListIterator iterator = EntityQuery.use(delegator).from('InventoryItemAndLocation').where(conditions)
                .orderBy('locationSeqId', 'productId', 'inventoryItemId').queryIterator()
        try {
            List<GenericValue> batch = nextBatch(iterator)
            while (batch && candidates.size() < MAX_MATCHES) {
                Map<String, String> openCountOf = openCountsOf(delegator, batch*.inventoryItemId)
                Set<String> known = knownLocations(delegator, facilityId, batch*.locationSeqId)
                unknownLocations?.addAll(batch*.locationSeqId.findAll { String locationSeqId -> !(locationSeqId in known) })
                candidates.addAll(batch.findAll { GenericValue inventoryItem ->
                    unusableReasonKey(inventoryItem, openCountOf[inventoryItem.inventoryItemId],
                            inventoryItem.locationSeqId in known) == null
                }.collect { GenericValue inventoryItem -> new HashMap(inventoryItem.getAllFields()) })
                batch = nextBatch(iterator)
            }
        } finally {
            iterator.close()
        }
        return candidates.take(MAX_MATCHES)
    }

    /**
     * The open (non-terminal) Count Item each of the given inventory items is part of, if any. The list holds at most
     * MAX_MATCHES ids, which stays within the number of values a database accepts in one IN condition.
     * @return the inventoryCountId of that open count by inventoryItemId
     */
    static Map<String, String> openCountsOf(Delegator delegator, List<String> inventoryItemIds) {
        Map<String, String> openCountOf = [:]
        if (!inventoryItemIds) {
            return openCountOf
        }
        List<GenericValue> openItems = EntityQuery.use(delegator).from('InventoryCountItem')
                .where(EntityCondition.makeCondition([
                        EntityCondition.makeCondition('inventoryItemId', EntityOperator.IN, inventoryItemIds),
                        EntityCondition.makeCondition('statusId', EntityOperator.NOT_IN,
                                ['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_CANCELLED'])]))
                .queryList()
        openItems.each { GenericValue countItem ->
            openCountOf[countItem.inventoryItemId] = countItem.inventoryCountId
        }
        return openCountOf
    }

    /**
     * Why an inventory item cannot be counted.
     * @return the label key of the reason, or null when it can be counted
     */
    static String unusableReasonKey(GenericValue inventoryItem, String openInventoryCountId, boolean locationKnown) {
        if (openInventoryCountId) {
            return 'ProductCycleCountReasonInOpenCount'
        }
        if (!inventoryItem.locationSeqId) {
            return 'ProductCycleCountReasonNoLocation'
        }
        // The database does not tie the location of stock to the facility's locations, so it can name one that is not there.
        if (!locationKnown) {
            return 'ProductCycleCountReasonUnknownLocation'
        }
        return (inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO) <= BigDecimal.ZERO ? 'ProductCycleCountReasonNoStock' : null
    }

    /**
     * Which of the given locations the facility has.
     */
    static Set<String> knownLocations(Delegator delegator, String facilityId, Collection<String> locationSeqIds) {
        List<String> wanted = locationSeqIds.findAll().unique(false)
        if (!wanted) {
            return [] as Set
        }
        return EntityQuery.use(delegator).from('FacilityLocation')
                .where(EntityCondition.makeCondition([
                        EntityCondition.makeCondition('facilityId', EntityOperator.EQUALS, facilityId),
                        EntityCondition.makeCondition('locationSeqId', EntityOperator.IN, wanted)]))
                .queryList()*.locationSeqId as Set
    }

    /**
     * The description of a status in the given locale, for a message to the user, or the status id when it has none.
     */
    static String describeStatus(Delegator delegator, String statusId, Locale locale) {
        GenericValue statusItem = EntityQuery.use(delegator).from('StatusItem').where('statusId', statusId).cache().queryOne()
        return statusItem?.get('description', locale) ?: statusId
    }

    /**
     * Take the write lock of a Cycle Count's header row for the rest of the transaction. Call it before reading anything the
     * decision depends on. A count that does not exist is left to the caller to report.
     *
     * The services that check a Cycle Count and then change it run one at a time for each count. They read the count or its
     * items, decide, and write. Two requests for the same count can read the same state at once and both go ahead: the last two
     * items submitted together leave the count waiting for each other, an item added while the count is approved is never
     * counted, and a count completed while an item is added ends with open work. Taking the count's header row first makes
     * the second request wait until the first has committed, and then read what it committed.
     *
     * The write sets a field that never changes after creation to its own value: the row is locked and nothing is altered.
     * A status would not do, because it can be committed by another request between the read and the write, and writing it
     * back would undo that change.
     */
    static void serialize(Delegator delegator, String inventoryCountId) {
        GenericValue inventoryCount = EntityQuery.use(delegator).from('InventoryCount')
                .where('inventoryCountId', inventoryCountId).select('inventoryCountId', 'createdByUserLogin').queryOne()
        if (inventoryCount) {
            delegator.storeByCondition('InventoryCount', [createdByUserLogin: inventoryCount.createdByUserLogin],
                    EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, inventoryCountId))
        }
    }

    /**
     * Take the write lock of an inventory item's row for the rest of the transaction, so that two Supervisors adding the same
     * inventory item to two different counts at once cannot both pass the "not in an open count" check: the second waits and
     * then sees the Count Item the first committed. The write sets the item's id, which never changes, to its own value and
     * alters nothing. Counts are locked before inventory items, and no service locks an inventory item and then a count of
     * another request that holds it, so the order cannot deadlock.
     */
    static void serializeInventoryItem(Delegator delegator, String inventoryItemId) {
        delegator.storeByCondition('InventoryItem', [inventoryItemId: inventoryItemId],
                EntityCondition.makeCondition('inventoryItemId', EntityOperator.EQUALS, inventoryItemId))
    }

    /**
     * The users who can be named as having counted the stock of a facility: the enabled logins of the people currently
     * assigned to it as worker, stocker, picker or packer.
     * @return one Map per login with its userLoginId and a description to show, in the order of the descriptions
     */
    static List<Map> facilityCounters(Delegator delegator, String facilityId) {
        List<String> partyIds = EntityQuery.use(delegator).from('FacilityParty')
                .where(EntityCondition.makeCondition([
                        EntityCondition.makeCondition('facilityId', EntityOperator.EQUALS, facilityId),
                        EntityCondition.makeCondition('roleTypeId', EntityOperator.IN, COUNTER_ROLES)]))
                .filterByDate().queryList()*.partyId.unique()
        if (!partyIds) {
            return []
        }
        return EntityQuery.use(delegator).from('UserLogin')
                .where(EntityCondition.makeCondition('partyId', EntityOperator.IN, partyIds))
                .queryList().findAll { GenericValue userLogin -> userLogin.enabled != 'N' }
                .collect { GenericValue userLogin ->
                    GenericValue person = EntityQuery.use(delegator).from('Person').where('partyId', userLogin.partyId).queryOne()
                    String name = person ? [person.firstName, person.lastName].findAll().join(' ') : ''
                    [userLoginId: userLogin.userLoginId,
                     description: name ? "${name} [${userLogin.userLoginId}]".toString() : userLogin.userLoginId]
                }.sort { Map counter -> counter.description }
    }

    /**
     * Whether a count of the facility's stock can be credited to a login: the user entering it, or one of the facility's
     * counters.
     */
    static boolean mayBeCreditedWithCount(Delegator delegator, String facilityId, String userLoginId, GenericValue enteredBy) {
        return userLoginId == enteredBy.userLoginId ||
                facilityCounters(delegator, facilityId).any { Map counter -> counter.userLoginId == userLoginId }
    }

    private InventoryCountWorker() { }

    /** The next MAX_MATCHES rows of the iterator, fewer at its end. */
    private static List<GenericValue> nextBatch(EntityListIterator iterator) {
        List<GenericValue> batch = []
        GenericValue row
        while (batch.size() < MAX_MATCHES && (row = iterator.next()) != null) {
            batch << row
        }
        return batch
    }

}
