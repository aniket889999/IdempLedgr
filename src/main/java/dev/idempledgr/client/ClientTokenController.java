package dev.idempledgr.client;

import java.util.UUID;

import dev.idempledgr.client.Clients.IssuedToken;
import dev.idempledgr.operator.Operators;
import dev.idempledgr.operator.Operators.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/clients/{clientId}/tokens")
class ClientTokenController {
    private final Clients clients;
    private final Operators operators;

    ClientTokenController(Clients clients, Operators operators) {
        this.clients = clients;
        this.operators = operators;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    IssuedToken issue(@RequestHeader(name = Operators.HEADER, required = false) String token,
                      @PathVariable UUID clientId) {
        String operator = operators.require(token, Role.CLIENTS);
        return clients.issue(clientId, operator);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeAll(@RequestHeader(name = Operators.HEADER, required = false) String token,
                   @PathVariable UUID clientId) {
        operators.require(token, Role.CLIENTS);
        clients.revokeAll(clientId);
    }
}
