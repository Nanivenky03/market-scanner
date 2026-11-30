package com.trading.scanner.swing.ops;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** The swing screen lives on the same port as the intraday screen, under /swing. */
@Controller
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingPageController {

    @GetMapping({"/swing", "/swing/"})
    public String page() {
        return "forward:/swing/index.html";
    }
}
