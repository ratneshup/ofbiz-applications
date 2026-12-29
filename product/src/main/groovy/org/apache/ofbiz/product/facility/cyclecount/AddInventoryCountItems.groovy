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
import org.apache.ofbiz.entity.GenericValue

/*
 * Data preparation for the Add Items screen of a Cycle Count: the inventory of the count's facility that matches the search
 * and can be counted.
 *
 * Items can be added only while the count is a draft. A search runs when the Find button was pressed; the matches are cut
 * into pages here, because they are checked against the open counts as a whole and not row by row in the database.
 */

GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
context.inventoryCount = inventoryCount
if (inventoryCount) {
    // Shown read-only on the find form, so the user sees whose locations the items are added from.
    String facilityName = from('Facility').where('facilityId', inventoryCount.facilityId).cache().queryOne()?.facilityName
    context.facilityDisplay = facilityName ? "${facilityName} [${inventoryCount.facilityId}]" : inventoryCount.facilityId
}
boolean addingOpen = inventoryCount && inventoryCount.statusId == 'INV_COUNT_CREATED'
context.addingOpen = addingOpen ? 'Y' : 'N'

if (addingOpen && parameters.searched == 'Y') {
    // The received dates are typed as text; the search takes them as Timestamps in the user's time zone.
    Map criteria = new HashMap(parameters)
    ['receivedFrom', 'receivedThru'].each { String name ->
        criteria[name] = parameters[name] ?
                ObjectType.simpleTypeOrObjectConvert(parameters[name], 'Timestamp', null, timeZone, locale, false) : null
    }
    Set<String> unknownLocations = [] as SortedSet
    List<Map> matches = InventoryCountWorker.findCandidates(delegator, inventoryCount.facilityId, criteria, unknownLocations)
    context.unknownLocations = unknownLocations.join(', ')
    int from = Math.min(viewIndex * viewSize, matches.size())
    List<Map> page = matches.subList(from, Math.min(from + viewSize, matches.size()))
    page.each { Map row -> row.inventoryCountId = inventoryCount.inventoryCountId }
    context.candidateItems = page
    context.candidateItemsSize = matches.size()
    context.candidatesTruncated = matches.size() == InventoryCountWorker.MAX_MATCHES ? 'Y' : 'N'
}
