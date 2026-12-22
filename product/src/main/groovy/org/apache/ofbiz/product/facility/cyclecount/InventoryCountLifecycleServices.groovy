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

import org.apache.ofbiz.entity.GenericValue

/*
 * The Supervisor's actions on a whole Cycle Count, as opposed to one of its items.
 */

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
    openItems.each { GenericValue item ->
        run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
                itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_CANCELLED', expectedStatusId: item.statusId])
    }
    return success('ProductUiLabels', 'ProductCycleCountCancelled',
            [inventoryCountId: inventoryCount.inventoryCountId, cancelled: openItems.size()], [cancelledCount: openItems.size()])
}

/**
 * Cancel one Count Item that has not been submitted: it is created or in progress, so nothing has been counted yet.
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
    require(['INV_CNTI_CREATED', 'INV_CNTI_IN_PROGRESS'].contains(item.statusId), 'ProductUiLabels',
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
