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

import java.util.regex.Pattern

/**
 * The limits of the upload of a filled-in Cycle Count CSV, named in one place. They keep one request from loading an
 * unbounded file or applying an unbounded number of rows, and they define what counts as a plain counted quantity.
 */
final class InventoryCountImportLimits {

    /** The largest file accepted, in bytes. */
    static final int MAX_FILE_BYTES = 5_000_000
    /** The most rows accepted in one file. */
    static final int MAX_ROWS = 2000
    /** A counted quantity: a plain non-negative number, with at most 12 whole digits and 6 decimals. */
    static final Pattern COUNTED_QUANTITY = ~/\d{1,12}(\.\d{1,6})?/

    private InventoryCountImportLimits() { }

}
