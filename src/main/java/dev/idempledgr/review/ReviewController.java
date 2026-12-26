package dev.idempledgr.review;

import dev.idempledgr.operator.Operators;
import dev.idempledgr.operator.Operators.Role;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ReviewController {
    private final ReviewQueue queue;
    private final Operators operators;

    ReviewController(ReviewQueue queue, Operators operators) {
        this.queue = queue;
        this.operators = operators;
    }

    @GetMapping("/review")
    ReviewQueue.Review review(@RequestHeader(name = Operators.HEADER, required = false) String token) {
        operators.require(token, Role.REVIEW);
        return queue.read();
    }

    @PostMapping("/review/conflicts/{id}/resolution")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void closeConflict(@RequestHeader(name = Operators.HEADER, required = false) String token,
                       @PathVariable long id, @RequestBody Resolution resolution) {
        String operator = operators.require(token, Role.APPROVE);
        if (resolution.note() == null || resolution.note().isBlank() || resolution.note().length() > 1_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "note must be 1 to 1000 characters");
        }
        queue.closeConflict(id, operator, resolution.note());
    }

    record Resolution(String note) {}
}
