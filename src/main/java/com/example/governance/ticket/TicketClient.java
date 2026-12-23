package com.example.governance.ticket;

import com.example.governance.domain.Model.Ticket;
import com.example.governance.policy.TicketProvider;

/**
 * Looks up one ticket. NOT_FOUND is reported only when the system is reachable and really has no such ticket;
 * every doubt (not configured, bad credentials, outage) is UNAVAILABLE, so it cannot fail a pull request.
 */
public interface TicketClient {
    TicketProvider provider();

    Ticket fetch(String repository, String key);
}
