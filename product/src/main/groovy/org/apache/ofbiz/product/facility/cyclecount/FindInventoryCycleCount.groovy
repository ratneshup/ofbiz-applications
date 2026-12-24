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

import org.apache.ofbiz.base.util.ObjectType
import org.apache.ofbiz.base.util.collections.PagedList
import org.apache.ofbiz.base.util.UtilValidate
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityFunction
import org.apache.ofbiz.entity.condition.EntityOperator

/*
 * Data preparation for the Find Inventory Cycle Count screen: the Supervisor's list of Cycle Counts.
 *
 * With no filter given the list holds every Cycle Count, newest first; the Supervisor narrows it by facility,
 * status, name or due date range, or finds one Cycle Count by its ID. Progress is derived here at read time, from the Count
 * Items of the counts on the current page, so it can never drift out of sync with the item statuses.
 */

List<EntityCondition> conditions = []
if (parameters.inventoryCountId) {
    conditions << EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, parameters.inventoryCountId)
}
if (parameters.facilityId) {
    conditions << EntityCondition.makeCondition('facilityId', EntityOperator.EQUALS, parameters.facilityId)
}
if (parameters.statusId) {
    conditions << EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, parameters.statusId)
}
if (parameters.countName) {
    // The name is matched whatever its letter case, as a search by name is expected to.
    conditions << EntityCondition.makeCondition(EntityFunction.upperField('countName'), EntityOperator.LIKE,
            EntityFunction.upper("%${parameters.countName}%".toString()))
}
if (parameters.dueDateFrom) {
    conditions << EntityCondition.makeCondition('dueDate', EntityOperator.GREATER_THAN_EQUAL_TO,
            ObjectType.simpleTypeOrObjectConvert(parameters.dueDateFrom, 'Timestamp', null, timeZone, locale, false))
}
if (parameters.dueDateThru) {
    conditions << EntityCondition.makeCondition('dueDate', EntityOperator.LESS_THAN_EQUAL_TO,
            ObjectType.simpleTypeOrObjectConvert(parameters.dueDateThru, 'Timestamp', null, timeZone, locale, false))
}

PagedList<GenericValue> pagedCounts = from('InventoryCount')
        .where(conditions)
        .orderBy('-createdDate', '-inventoryCountId')
        .queryPagedList(viewIndex, viewSize)
List<Map> inventoryCounts = []
List<String> countIds = pagedCounts.getData()*.inventoryCountId
if (UtilValidate.isNotEmpty(countIds)) {
    Map<String, Integer> totalItems = [:].withDefault { 0 }
    Map<String, Integer> terminalItems = [:].withDefault { 0 }
    // One row per count and status holds the number of items, so the rows read are few however many items a count has.
    from('InventoryCountItemStatusCount')
            .where(EntityCondition.makeCondition('inventoryCountId', EntityOperator.IN, countIds))
            .queryList()
            .each { GenericValue statusCount ->
                totalItems[statusCount.inventoryCountId] += statusCount.itemCount as int
                if (['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_CANCELLED'].contains(statusCount.statusId)) {
                    terminalItems[statusCount.inventoryCountId] += statusCount.itemCount as int
                }
            }
    pagedCounts.getData().each { GenericValue count ->
        Map row = new HashMap(count.getAllFields())
        row.totalItems = totalItems[count.inventoryCountId]
        row.terminalItems = terminalItems[count.inventoryCountId]
        inventoryCounts << row
    }
}
context.inventoryCounts = inventoryCounts
context.inventoryCountsSize = pagedCounts.getSize()
