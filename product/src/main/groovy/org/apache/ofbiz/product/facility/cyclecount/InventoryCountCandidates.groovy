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

import org.apache.ofbiz.base.util.UtilProperties
import org.apache.ofbiz.entity.Delegator
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator
import org.apache.ofbiz.entity.util.EntityQuery

/**
 * The search behind adding inventory to a Cycle Count, shared by the Add Items screen and the services that add the items,
 * so that what the screen offers is exactly what the services accept.
 *
 * Only non-serialized inventory of the count's facility is searched, by product, location (or its zone), container, lot,
 * serial number and the range of dates it was received. Each match says whether it can be counted and, if it
 * cannot, why: it is already in an open count, has no location, or has no stock on hand.
 */
class InventoryCountCandidates {

    /** The part of the criteria that names a place in the warehouse and is matched on the facility's locations. */
    static final List<String> ZONE_FIELDS = ['areaId', 'aisleId', 'sectionId', 'levelId', 'positionId']
    /** Upper bound on the matches listed, so that a broad search stays responsive. */
    static final int MAX_MATCHES = 1000

    /**
     * Find the inventory in a facility that matches the criteria.
     * The receivedFrom and receivedThru criteria are Timestamps, already converted by the caller.
     * @return one Map per inventory item with its fields, its location's zone, usable (true when it can be counted) and
     *         unusableReasonKey and unusableReason (the label key and its message, set only when it cannot)
     */
    static List<Map> findCandidates(Delegator delegator, String facilityId, Map criteria, Locale locale) {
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
        List<GenericValue> inventoryItems = EntityQuery.use(delegator).from('InventoryItemAndLocation').where(conditions)
                .orderBy('locationSeqId', 'productId', 'inventoryItemId').maxRows(MAX_MATCHES).queryList()
        if (!inventoryItems) {
            return []
        }

        Map<String, String> openCountOf = openCountsOf(delegator, inventoryItems*.inventoryItemId)

        List<Map> rows = inventoryItems.collect { GenericValue inventoryItem ->
            Map row = new HashMap(inventoryItem.getAllFields())
            String reasonKey = unusableReasonKey(inventoryItem, openCountOf[inventoryItem.inventoryItemId])
            row.usable = reasonKey == null
            row.unusableReasonKey = reasonKey
            if (reasonKey) {
                row.unusableReason = UtilProperties.getMessage('ProductUiLabels', reasonKey,
                        [inventoryCountId: openCountOf[inventoryItem.inventoryItemId]], locale)
            }
            return row
        }
        // What can be added comes first, in the location order of the search, so that it is not buried on a later page.
        return rows.sort { Map row -> row.usable ? 0 : 1 }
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
                        EntityCondition.makeCondition('statusId', EntityOperator.NOT_IN, InventoryCountStatuses.ITEM_TERMINAL)]))
                .queryList()
        openItems.each { GenericValue countItem ->
            openCountOf[countItem.inventoryItemId] = countItem.inventoryCountId
        }
        return openCountOf
    }

    /**
     * The open Count Item of an inventory item in a count other than the given one, if any. A recount puts an item back into
     * work, so the inventory must not have been taken into another count since the item was rejected.
     * @return the inventoryCountId of that other count, or null when there is none
     */
    static String openCountOutside(Delegator delegator, String inventoryItemId, String inventoryCountId) {
        GenericValue openItem = EntityQuery.use(delegator).from('InventoryCountItem')
                .where(EntityCondition.makeCondition([
                        EntityCondition.makeCondition('inventoryItemId', EntityOperator.EQUALS, inventoryItemId),
                        EntityCondition.makeCondition('inventoryCountId', EntityOperator.NOT_EQUAL, inventoryCountId),
                        EntityCondition.makeCondition('statusId', EntityOperator.NOT_IN, InventoryCountStatuses.ITEM_TERMINAL)]))
                .queryFirst()
        return openItem?.inventoryCountId
    }

    /**
     * Why an inventory item cannot be counted.
     * @return the label key of the reason, or null when it can be counted
     */
    static String unusableReasonKey(GenericValue inventoryItem, String openInventoryCountId) {
        if (openInventoryCountId) {
            return 'ProductCycleCountReasonInOpenCount'
        }
        if (!inventoryItem.locationSeqId) {
            return 'ProductCycleCountReasonNoLocation'
        }
        return (inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO) <= BigDecimal.ZERO ? 'ProductCycleCountReasonNoStock' : null
    }

}
