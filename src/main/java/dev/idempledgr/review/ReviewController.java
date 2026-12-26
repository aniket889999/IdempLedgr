package dev.idempledgr.review;

import dev.idempledgr.operator.Operators;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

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
        operators.require(token);
        return queue.read();
    }
}
