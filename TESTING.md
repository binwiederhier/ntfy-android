# Testing

## Manual testing steps

* Upgrade from old version
* Subscribe to topic
  * With instant delivery
  * With other server
  * Deep link subscribe
* Sending messages
  * Tags/emojis
  * Titles
  * Priority, in particular that high/max priority messages vibrate
* Main view
  * Multi-delete 
  * Toggle global mute
* Subscription groups
  * Create, rename, reorder and delete groups
  * Collapse/expand groups; state survives an app restart
  * Move multiple topics to a group (target group expands automatically)
  * Delete a group; its topics stay and move to "Ungrouped"
  * Change a topic's settings or mute it; it stays in its group
  * Subscribe with a group selected
  * Backup and restore; groups and assignments are preserved
  * Upgrade from a version without groups
* Detail view
  * Toggle per-topic mute
  * Toggle instant delivery
  * Send message while in detail view (should show notification)
  * Check if notifications get canceled when sending message
  * Clear notifications
  * Send test notification
