package dev.idempledgr.demo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/demo")
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class DemoController {
    private final DemoData data;
    private final BankProxy proxy;
    private final LedgerComparison comparison;

    DemoController(DemoData data, BankProxy proxy, LedgerComparison comparison) {
        this.data = data;
        this.proxy = proxy;
        this.comparison = comparison;
    }

    @GetMapping("/state")
    DemoData.State state() {
        return data.state();
    }

    @GetMapping("/bank-link")
    BankLink bankLink() {
        return new BankLink(proxy.enabled());
    }

    @PutMapping("/bank-link")
    BankLink changeBankLink(@RequestBody BankLink link) {
        if (link.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Set enabled to true or false");
        }
        return new BankLink(proxy.setEnabled(link.enabled()));
    }

    @PostMapping("/comparison")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LedgerComparison.Report startComparison() {
        return comparison.start();
    }

    @GetMapping("/comparison")
    LedgerComparison.Report comparison() {
        return comparison.report();
    }

    record BankLink(Boolean enabled) {}
}
