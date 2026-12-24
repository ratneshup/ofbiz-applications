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
 * The services of a Cycle Count as a whole: creating it, editing its header and adding its items, approving, cancelling and
 * completing it (and cancelling one of its items), and the status changes behind them.
 *
 * Every transition of a Cycle Count or of a Count Item goes through changeInventoryCountStatus and
 * changeInventoryCountItemStatus, so that it is validated against StatusValidChange, is applied under the count's lock, and
 * always leaves an InventoryCountStatus audit row. The other services build on these instead of writing statuses themselves.
 */

/**
 * Add one inventory item to a draft Cycle Count as a Count Item. The item starts as Created, with no worker assigned; the user
 * who submits its count is the one it is credited to.
 *
 * The inventory item must belong to the count's facility and be countable: not already in an open count, with a location
 * and with stock on hand. The check is made here as well as on the Add Items screen, because the inventory can change
 * between the search and the click.
 * @return Map with the new itemSeqId.
 */
Map addInventoryCountItem() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(inventoryCount.statusId == 'INV_COUNT_CREATED', 'ProductUiLabels', 'ProductCycleCountItemsOnlyInDraft')
    // The count is locked above and the inventory item here, so that a second count adding the same item waits for this one.
    InventoryCountWorker.serializeInventoryItem(delegator, parameters.inventoryItemId)
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', parameters.inventoryItemId).queryOne()
    require(inventoryItem && inventoryItem.facilityId == inventoryCount.facilityId
            && inventoryItem.inventoryItemTypeId == 'NON_SERIAL_INV_ITEM',
            'ProductUiLabels', 'ProductCycleCountInventoryNotInFacility', [inventoryItemId: parameters.inventoryItemId])
    String openCountId = InventoryCountWorker.openCountsOf(delegator, [inventoryItem.inventoryItemId])[inventoryItem.inventoryItemId]
    boolean locationKnown = inventoryItem.locationSeqId in
            InventoryCountWorker.knownLocations(delegator, inventoryCount.facilityId, [inventoryItem.locationSeqId])
    String reasonKey = InventoryCountWorker.unusableReasonKey(inventoryItem, openCountId, locationKnown)
    require(!reasonKey, 'ProductUiLabels', reasonKey, [inventoryCountId: openCountId])

    Map itemResult = run(service: 'createInventoryCountItem', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_CNTI_CREATED', productId: inventoryItem.productId, inventoryItemId: inventoryItem.inventoryItemId,
            locationSeqId: inventoryItem.locationSeqId])
    run(service: 'createInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            itemSeqId: itemResult.itemSeqId, statusId: 'INV_CNTI_CREATED'])
    return success([itemSeqId: itemResult.itemSeqId])
}

/**
 * Create an empty Cycle Count: the header only, with its Created audit row. The Supervisor adds the inventory to count
 * in a second step, so that the choice of items can be made by searching and ticking rather than by typing criteria.
 *
 * A Cycle Count always starts as Created. The status is not an input, so a caller cannot start a count in any other status
 * and skip the validated transitions that every later change goes through.
 * @return Map with the new inventoryCountId.
 */
Map createCycleCount() {
    // The service engine accepts a name of spaces only, which would leave the count without a visible name.
    require(!parameters.countName.isBlank(), 'ProductUiLabels', 'ProductCycleCountNameRequired')
    require(from('Facility').where('facilityId', parameters.facilityId).queryOne() as boolean, 'ProductUiLabels',
            'ProductCycleCountFacilityNotFound', [facilityId: parameters.facilityId])
    Map countResult = run(service: 'createInventoryCount', with: [countName: parameters.countName,
            facilityId: parameters.facilityId, statusId: 'INV_COUNT_CREATED', dueDate: parameters.dueDate])
    run(service: 'createInventoryCountStatus', with: [inventoryCountId: countResult.inventoryCountId,
            statusId: 'INV_COUNT_CREATED'])
    return success('ProductUiLabels', 'ProductCycleCountHeaderCreated', [inventoryCountId: countResult.inventoryCountId],
            [inventoryCountId: countResult.inventoryCountId])
}

/**
 * Change the name and the due date of a Cycle Count that is still a draft or approved. The status is left as it is.
 *
 * Each field that changes is recorded in its own InventoryCountStatus row, with the count's current status and a note of the
 * old and the new value. A field that is submitted unchanged is not recorded, and nothing is written when neither changes.
 * @return Map with the standard success response.
 */
Map updateInventoryCountHeader() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(['INV_COUNT_CREATED', 'INV_COUNT_APPROVED'].contains(inventoryCount.statusId), 'ProductUiLabels',
            'ProductCycleCountNotEditable', [inventoryCountId: inventoryCount.inventoryCountId,
            status: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])
    require(!parameters.countName.isBlank(), 'ProductUiLabels', 'ProductCycleCountNameRequired')

    List<String> notes = []
    if (parameters.countName != inventoryCount.countName) {
        notes << label('ProductUiLabels', 'ProductCycleCountNameChangedNote',
                [oldValue: shortName(inventoryCount.countName), newValue: shortName(parameters.countName)])
    }
    if (parameters.dueDate != inventoryCount.dueDate) {
        notes << label('ProductUiLabels', 'ProductCycleCountDueDateChangedNote',
                [oldValue: noteDate(inventoryCount.dueDate), newValue: noteDate(parameters.dueDate)])
    }
    if (notes) {
        run(service: 'updateInventoryCount', with: [inventoryCountId: inventoryCount.inventoryCountId,
                countName: parameters.countName, dueDate: parameters.dueDate])
        notes.each { String note ->
            run(service: 'createInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
                    statusId: inventoryCount.statusId, changeReason: note])
        }
    }
    return success('ProductUiLabels', 'ProductCycleCountHeaderUpdated', [inventoryCountId: inventoryCount.inventoryCountId], [:])
}

/**
 * Approve a draft Cycle Count: it moves to approved, which opens its items for counting and closes the count to new items.
 * The items are countable as they are added (they are Created), so only the header changes. A count with no items is refused, since
 * there would be nothing to count, and so is a count whose items are all cancelled.
 *
 * The header's change is the approving Manager's own.
 * @return Map with the number of items the count holds.
 */
Map approveInventoryCount() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    Map countArgs = [inventoryCountId: inventoryCount.inventoryCountId,
                     status: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)]
    require(inventoryCount.statusId == 'INV_COUNT_CREATED', 'ProductUiLabels', 'ProductCycleCountNotDraft', countArgs)
    List<GenericValue> items = from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId)
            .orderBy('itemSeqId').queryList()
    require(items.any { GenericValue item -> item.statusId != 'INV_CNTI_CANCELLED' }, 'ProductUiLabels',
            'ProductCycleCountNoItemsToApprove', countArgs)

    run(service: 'changeInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_COUNT_APPROVED', expectedStatusId: 'INV_COUNT_CREATED', changeReason: parameters.changeReason])
    return success('ProductUiLabels', 'ProductCycleCountApproved',
            [inventoryCountId: inventoryCount.inventoryCountId, itemCount: items.size()], [itemCount: items.size()])
}

/**
 * Cancel a Cycle Count that is not yet finished: the count becomes cancelled and every item that is not yet completed,
 * rejected or cancelled is cancelled with it. An item in one of those statuses keeps it. No inventory is adjusted.
 *
 * The header's change and the change of each item are the Manager's own: the items are cancelled because the Manager cancelled
 * the count. The header and its items change in one transaction, so a failure leaves the count as it was.
 * @return Map with the number of items cancelled.
 */
Map cancelInventoryCount() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(['INV_COUNT_CREATED', 'INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId), 'ProductUiLabels',
            'ProductCycleCountNotCancellable', [inventoryCountId: inventoryCount.inventoryCountId,
            status: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])

    run(service: 'changeInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_COUNT_CANCELLED', expectedStatusId: inventoryCount.statusId, changeReason: parameters.changeReason])
    List<GenericValue> openItems = from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId)
            .orderBy('itemSeqId').queryList().findAll { !['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_CANCELLED'].contains(it.statusId) }
    String itemReason = parameters.changeReason ?: label('ProductUiLabels', 'ProductCycleCountCancelledReason')
    openItems.each { GenericValue item ->
        run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
                itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_CANCELLED', expectedStatusId: item.statusId,
                changeReason: itemReason])
    }
    return success('ProductUiLabels', 'ProductCycleCountCancelled',
            [inventoryCountId: inventoryCount.inventoryCountId, cancelled: openItems.size()], [cancelledCount: openItems.size()])
}

/**
 * Cancel one Count Item that has not been submitted: it is still created, so nothing has been counted yet.
 * It works while the count is a draft, approved or in review, and the count is not touched except that, as with any item
 * leaving work, it moves on to review when this was the last item still to count. An item that has been submitted carries a
 * counted quantity and is rejected by the Supervisor instead, so it is refused here.
 *
 * The change is the Manager's own. The inventory of the item is free for another count afterwards.
 * @return Map with the standard success response.
 */
Map cancelInventoryCountItem() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(['INV_COUNT_CREATED', 'INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId), 'ProductUiLabels',
            'ProductCycleCountNotCancellable', [inventoryCountId: inventoryCount.inventoryCountId,
            status: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(item.statusId != 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountItemSubmittedReject', itemKey)
    require(item.statusId == 'INV_CNTI_CREATED', 'ProductUiLabels',
            'ProductCycleCountItemNotCancellable', [itemSeqId: item.itemSeqId,
            status: InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)])

    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_CANCELLED', expectedStatusId: item.statusId,
            changeReason: parameters.changeReason])
    return success('ProductUiLabels', 'ProductCycleCountItemCancelled', itemKey, [:])
}

/**
 * Complete a Cycle Count that is in review: the count becomes completed, which closes it. It can be completed only when it
 * has items and every one of them is completed, rejected or cancelled, so no counting or decision is left open.
 * The items are not touched and no inventory is adjusted here, since each item's adjustment was made or refused when the
 * Supervisor decided on it.
 *
 * The conditions are checked here and not only by the screen, so a page left open cannot complete a count that has since
 * received new work, such as an item added meanwhile.
 * @return Map with the number of items the count holds.
 */
Map completeInventoryCount() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    Map countArgs = [inventoryCountId: inventoryCount.inventoryCountId,
                     status: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)]
    require(inventoryCount.statusId == 'INV_COUNT_REVIEW', 'ProductUiLabels', 'ProductCycleCountNotCompletable', countArgs)
    List<GenericValue> items = from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId).queryList()
    require(items as boolean, 'ProductUiLabels', 'ProductCycleCountNoItemsToComplete', countArgs)
    int openItems = items.count { !['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_CANCELLED'].contains(it.statusId) }
    require(!openItems, 'ProductUiLabels', 'ProductCycleCountHasOpenItems',
            [inventoryCountId: inventoryCount.inventoryCountId, openItems: openItems])

    run(service: 'changeInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_COUNT_COMPLETED', expectedStatusId: 'INV_COUNT_REVIEW', changeReason: parameters.changeReason])
    return success('ProductUiLabels', 'ProductCycleCountCompleted',
            [inventoryCountId: inventoryCount.inventoryCountId, itemCount: items.size()], [itemCount: items.size()])
}

/**
 * Move an Inventory Count (Cycle Count header) to another status.
 * @return Map with the previousStatusId.
 */
Map changeInventoryCountStatus() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    requireTransition(inventoryCount.statusId, parameters.statusId, parameters.expectedStatusId)
    run(service: 'updateInventoryCount', with: [inventoryCountId: inventoryCount.inventoryCountId, statusId: parameters.statusId])
    run(service: 'createInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: parameters.statusId, changeReason: parameters.changeReason])
    return success([previousStatusId: inventoryCount.statusId])
}

/**
 * Move an Inventory Count Item to another status, optionally setting a few workflow fields in the same atomic write. When the
 * item moves out of the pre-review statuses, the Cycle Count is then let advance to review if no item remains in one.
 * @return Map with the previousStatusId.
 */
Map changeInventoryCountItemStatus() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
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
    requireTransition(item.statusId, parameters.statusId, parameters.expectedStatusId)
    run(service: 'updateInventoryCountItem', with: itemKey + [statusId: parameters.statusId] + fieldUpdates)
    run(service: 'createInventoryCountStatus', with: itemKey + [statusId: parameters.statusId,
            changeReason: parameters.changeReason])
    // Only an item that leaves the pre-review statuses can be the last one the count was waiting for, so any other change
    // skips the check and its rescan of the count's items.
    if (parameters.statusId != 'INV_CNTI_CREATED') {
        run(service: 'advanceInventoryCountToReview', with: [inventoryCountId: item.inventoryCountId])
    }
    return success([previousStatusId: item.statusId])
}

/**
 * Advance an approved Cycle Count to review once none of its items is in a pre-review state. The advance is automatic and is
 * recorded under the user whose change completed the count's counting, with a reason that says it was automatic. It is
 * one-way: a Cycle Count that is not approved is left alone, so a count never moves back out of review.
 * @return Map with advanced, true when the Cycle Count moved to review.
 */
Map advanceInventoryCountToReview() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    if (inventoryCount.statusId != 'INV_COUNT_APPROVED') {
        return success([advanced: false])
    }
    // Counted in the database, not loaded: a file of many rows runs this check once per row.
    long preReviewItems = from('InventoryCountItem').where(EntityCondition.makeCondition([
            EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, inventoryCount.inventoryCountId),
            EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, 'INV_CNTI_CREATED')])).queryCount()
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
    // A location removed after the item was added has nothing to stamp, and must not stop the count being finalised.
    if (from('FacilityLocation').where(facilityId: parameters.facilityId, locationSeqId: parameters.locationSeqId).queryCount()) {
        delegator.createOrStore(makeValue('ProductFacilityLocation', key + [lastCountDate: countDate]))
    }
    return success()
}

/**
 * Stop the service unless the change is a StatusValidChange transition from the expected status. The callers lock the count
 * before reading the current status, so it cannot change before the new one is written.
 */
private void requireTransition(String currentStatusId, String newStatusId, String expectedStatusId) {
    Map messageArgs = [fromStatusId: currentStatusId, toStatusId: newStatusId,
            expectedStatusId: expectedStatusId, currentStatusId: currentStatusId]
    require(!expectedStatusId || expectedStatusId == currentStatusId, 'ProductUiLabels', 'ProductCycleCountStatusConflict',
            messageArgs)
    require(from('StatusValidChange').where('statusId', currentStatusId, 'statusIdTo', newStatusId).queryOne() as boolean,
            'ProductUiLabels', 'ProductCycleCountInvalidTransition', messageArgs)
}

/**
 * A count name cut short enough for two of them to fit in the note of an audit row.
 */
private String shortName(String countName) {
    return countName?.length() > 100 ? countName.take(97) + '...' : countName
}

/**
 * A due date as written in the note of an audit row, in the time zone of the user who made the change. A caller that gives
 * no time zone gets the server's.
 */
private String noteDate(Timestamp date) {
    return date ? UtilDateTime.timeStampToString(date, 'yyyy-MM-dd HH:mm', parameters.timeZone ?: TimeZone.getDefault(),
            parameters.locale ?: Locale.getDefault()) : ''
}

/**
 * Count Item fields a workflow service may set together with a status change.
 * @return the field names
 */
private List<String> updatableItemFields() {
    return ['countedByUserLogin', 'quantity', 'systemQuantityOnHand', 'submittedDate', 'physicalInventoryId', 'comments']
}
