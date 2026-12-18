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

import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator

import java.sql.Timestamp

/*
 * Shared helpers of the Inventory Cycle Count workflow services.
 *
 * Every transition of a Cycle Count or of a Count Item goes through changeInventoryCountStatus and
 * changeInventoryCountItemStatus, so that it is validated against StatusValidChange, is applied atomically, and always
 * leaves an InventoryCountStatus audit row. The workflow services (add item, submit, accept, reject, recount, approve, cancel
 * and complete) build on these instead of writing statuses themselves.
 */

/**
 * Move an Inventory Count (Cycle Count header) to another status.
 * @return Map with the previousStatusId.
 */
Map changeInventoryCountStatus() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    switchStatus('InventoryCount', [inventoryCountId: inventoryCount.inventoryCountId], inventoryCount.statusId,
            parameters.statusId, parameters.expectedStatusId, [:])
    InventoryCountAudit.record(delegator, parameters.userLogin, inventoryCount.inventoryCountId, null, parameters.statusId,
            parameters.changeReason)
    return success([previousStatusId: inventoryCount.statusId])
}

/**
 * Move an Inventory Count Item to another status, optionally setting a few workflow fields in the same atomic write. When the
 * item moves out of the pre-review statuses, the Cycle Count is then let advance to review if no item remains in one.
 * @return Map with the previousStatusId.
 */
Map changeInventoryCountItemStatus() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    // A field that was not given is left as it is, so a null never overwrites a value. Zero is a value: only null is skipped.
    Map fieldUpdates = [:]
    updatableItemFields().each { String field ->
        if (parameters[field] != null) {
            fieldUpdates[field] = parameters[field]
        }
    }
    switchStatus('InventoryCountItem', itemKey, item.statusId, parameters.statusId, parameters.expectedStatusId, fieldUpdates)
    InventoryCountAudit.record(delegator, parameters.userLogin, item.inventoryCountId, item.itemSeqId, parameters.statusId,
            parameters.changeReason)
    // Only an item that leaves the pre-review statuses can be the last one the count was waiting for, so any other change
    // skips the check and its rescan of the count's items.
    if (!InventoryCountStatuses.ITEM_PRE_REVIEW.contains(parameters.statusId)) {
        run(service: 'advanceInventoryCountToReview', with: [inventoryCountId: item.inventoryCountId])
    }
    return success([previousStatusId: item.statusId])
}

/**
 * Advance an approved Cycle Count to review once none of its items is in a pre-review state. The advance is automatic and is
 * recorded under the user whose change completed the count's counting, with a reason that says it was automatic. It is
 * one-way: a Cycle Count that is not approved is left alone, so a later recount item never moves a count back out of review.
 * @return Map with advanced, true when the Cycle Count moved to review.
 */
Map advanceInventoryCountToReview() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    if (inventoryCount.statusId != 'INV_COUNT_APPROVED') {
        return success([advanced: false])
    }
    // Counted in the database, not loaded: a file of many rows runs this check once per row.
    long preReviewItems = from('InventoryCountItem').where(EntityCondition.makeCondition([
            EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, inventoryCount.inventoryCountId),
            EntityCondition.makeCondition('statusId', EntityOperator.IN, InventoryCountStatuses.ITEM_PRE_REVIEW)])).queryCount()
    if (preReviewItems > 0 || from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId).queryCount() == 0) {
        return success([advanced: false])
    }
    run(service: 'changeInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_COUNT_REVIEW', expectedStatusId: 'INV_COUNT_APPROVED',
            changeReason: label('ProductUiLabels', 'ProductCycleCountAutoAdvanceReason')])
    return success([advanced: true])
}

/**
 * Record when a product was last counted at a location: the stamp a finalised count leaves on ProductFacilityLocation.
 * The row is created when the product/location combination has none yet. It is written with create-or-store, which stores
 * only the fields given, so the other fields of an existing row, such as its minimum stock, are left as they are. Create-or-store
 * is a read followed by a create or a store, so two requests that stamp a product and location with no row yet can both try
 * to create it. The one that loses fails on the duplicate key, rolls back with its Accept or submit, and succeeds when retried.
 * @return Map with the standard success response.
 */
Map stampProductFacilityLocationCountDate() {
    Timestamp countDate = parameters.countDate ?: UtilDateTime.nowTimestamp()
    Map key = [productId: parameters.productId, facilityId: parameters.facilityId, locationSeqId: parameters.locationSeqId]
    delegator.createOrStore(makeValue('ProductFacilityLocation', key + [lastCountDate: countDate]))
    return success()
}

/**
 * Validate a status change against StatusValidChange and apply it, together with extra field values, in one conditional
 * update that only matches while the row is still in the status that was read. A concurrent change to the same row
 * therefore makes this one fail instead of silently overwriting it.
 * An invalid or conflicting change stops the service with the matching message.
 */
private void switchStatus(String entityName, Map key, String currentStatusId, String newStatusId, String expectedStatusId,
        Map extraFields) {
    Map messageArgs = [fromStatusId: currentStatusId, toStatusId: newStatusId,
            expectedStatusId: expectedStatusId, currentStatusId: currentStatusId]
    require(!expectedStatusId || expectedStatusId == currentStatusId, 'ProductUiLabels', 'ProductCycleCountStatusConflict',
            messageArgs)
    require(from('StatusValidChange').where('statusId', currentStatusId, 'statusIdTo', newStatusId).queryOne() as boolean,
            'ProductUiLabels', 'ProductCycleCountInvalidTransition', messageArgs)
    List<EntityCondition> conditions = key.collect { String field, Object value ->
        EntityCondition.makeCondition(field, EntityOperator.EQUALS, value)
    }
    conditions << EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, currentStatusId)
    int updated = delegator.storeByCondition(entityName, [statusId: newStatusId] + extraFields,
            EntityCondition.makeCondition(conditions, EntityOperator.AND))
    require(updated == 1, 'ProductUiLabels', 'ProductCycleCountStatusChangedMeanwhile', messageArgs)
}

/**
 * Count Item fields a workflow service may set together with a status change.
 * @return the field names
 */
private List<String> updatableItemFields() {
    return ['countedByUserLogin', 'parentItemSeqId', 'quantity', 'systemQuantityOnHand', 'physicalInventoryId', 'comments']
}
