# Autonomous Hotel Operations Agent

An event-driven Java 17 autonomous agent that manages daily operations for a 20-room, 4-floor hotel via REST API—handling room assignments, housekeeping, maintenance dispatches, guest messaging, and mid-day operational emergencies.

## Features

- **Real-Time Event Processing & Hourly Sync:** Polls `/events` with cursor tracking and event deduplication while refreshing `/bookings` every hotel hour to capture upcoming arrivals and guest preferences.
- **Constraint-Based Room Allocation:**
  - Enforces room tier rules (`single` $\le$ `double` $\le$ `family`; allows upgrades, never downgrades).
  - Restricts `step_free` bookings to Floor 1.
  - Parses booking comments for floor height and quiet-room preferences.
- **Housekeeping & Maintenance Queues:** Manages 2 cleaners (30-minute turns, strictly avoiding occupied rooms) and 1 repair technician (45-minute jobs) to meet turnaround SLAs.
- **Guest Message Classification & Escalation:** Categorizes incoming messages across all 8 required topics (`room_problem`, `noise`, `late_arrival`, `early_checkin`, `refund`, `lost_property`, `safety`, `question`), supports multilingual queries, triggers maintenance dispatches when needed, and escalates `refund` or `safety` cases to a manager without making unauthorized refund promises.
- **Mid-Day Emergency Notice Handling:** Parses plain-English notices to block affected rooms/floors, relocate guests, and schedule cleaning before the deadline—plus includes a CLI manual override mode.
- **Resilient API Client:** Built-in request throttling (< 5 req/sec) and exponential-backoff retries to handle intermittent `503`/`504` responses from the legacy hotel system.

## Tech Stack

- **Language:** Java 17+
- **Libraries:** Standard JDK (`java.net.http.HttpClient`, `java.util.regex`, `java.util`) — zero external dependencies.

## Setup & Usage

1. **Set your API key** as an environment variable (never hardcode credentials):

   **Windows (Command Prompt):**
   ```cmd
   set HOTEL_API_KEY=your_api_key_here
