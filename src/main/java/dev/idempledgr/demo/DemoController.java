package dev.idempledgr.demo;

import dev.idempledgr.operator.Operators;
import dev.idempledgr.operator.Operators.Role;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/demo")
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class DemoController {
    private static final String AUTH = HttpHeaders.AUTHORIZATION;

    private final DemoData data;
    private final BankProxy proxy;
    private final LedgerComparison comparison;
    private final DemoLogin login;
    private final DemoSessions sessions;
    private final OverviewCache overview;
    private final BankFilePortal files;
    private final Operators operators;

    DemoController(DemoData data, BankProxy proxy, LedgerComparison comparison, DemoLogin login,
                   DemoSessions sessions, OverviewCache overview, BankFilePortal files, Operators operators) {
        this.data = data;
        this.proxy = proxy;
        this.comparison = comparison;
        this.login = login;
        this.sessions = sessions;
        this.overview = overview;
        this.files = files;
        this.operators = operators;
    }

    @PostMapping("/session")
    ResponseEntity<Session> signIn(@RequestBody Credentials credentials, HttpServletRequest request) {
        DemoLogin.Kind kind = login.signIn(credentials.username(), credentials.password());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessions.open(kind, request.isSecure()).toString())
                .body(new Session(kind));
    }

    @DeleteMapping("/session")
    ResponseEntity<Void> signOut(HttpServletRequest request) {
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, sessions.close(request.isSecure()).toString()).build();
    }

    @GetMapping("/wallet")
    DemoData.Wallet wallet(@RequestHeader(name = AUTH, required = false) String client) {
        login.requireCustomer(client);
        return data.wallet();
    }

    @GetMapping(value = "/state", produces = MediaType.APPLICATION_JSON_VALUE)
    String state(@RequestHeader(name = AUTH, required = false) String client,
                         @RequestHeader(name = Operators.HEADER, required = false) String operator) {
        login.requireAnyone(client, operator);
        return overview.read();
    }

    @GetMapping("/bank-link")
    BankLink bankLink(@RequestHeader(name = AUTH, required = false) String client,
                      @RequestHeader(name = Operators.HEADER, required = false) String operator) {
        login.requireAnyone(client, operator);
        return new BankLink(proxy.link());
    }

    @PutMapping("/bank-link")
    BankLink changeBankLink(@RequestHeader(name = AUTH, required = false) String client,
                            @RequestHeader(name = Operators.HEADER, required = false) String operator,
                            @RequestBody BankLink link) {
        login.requireAnyone(client, operator);
        if (link.mode() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Set mode to ONLINE, REPLIES_LOST or OFFLINE");
        }
        if (comparison.running()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait for the comparison to finish");
        }
        proxy.change(link.mode());
        return new BankLink(proxy.link());
    }

    @GetMapping("/bank-file")
    BankFilePortal.BankFile bankFile(@RequestHeader(name = Operators.HEADER, required = false) String operator) {
        operators.require(operator, Role.UPLOAD);
        return files.today();
    }

    @PostMapping("/comparison")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LedgerComparison.Report startComparison(@RequestHeader(name = AUTH, required = false) String client,
                                            @RequestHeader(name = Operators.HEADER, required = false) String operator) {
        login.requireAnyone(client, operator);
        return comparison.start();
    }

    @GetMapping("/comparison")
    LedgerComparison.Report comparison(@RequestHeader(name = AUTH, required = false) String client,
                                       @RequestHeader(name = Operators.HEADER, required = false) String operator) {
        login.requireAnyone(client, operator);
        return comparison.report();
    }

    record Session(DemoLogin.Kind role) {}

    record Credentials(String username, String password) {}

    record BankLink(BankProxy.Link mode) {}
}
