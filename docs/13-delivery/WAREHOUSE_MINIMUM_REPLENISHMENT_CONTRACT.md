# Warehouse stock minimums

An authorized warehouse manager can record or disable a minimum for an active company warehouse location and stock item. Each change appends an audited revision in the item's current unit. The form uses the location, item and rule versions to detect concurrent changes. Existing locations and items begin without a minimum.

The replenishment workspace compares the current authorized free-stock observation with the recorded minimum and offers the positive difference as a quantity for a new draft. A draft remains subject to warehouse technical review and the existing purchasing workflow. Missing stock visibility or a changed unit makes the gap unavailable.

Company configuration supplies the actual minimum quantities and reasons. This command creates no automatic purchase or replenishment approval.
