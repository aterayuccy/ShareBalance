package com.example.demo.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class PageController {
    @GetMapping({"/portfolio", "/portfolio/", "/guide", "/guide/"})
    public String applicationPage() {
        return "forward:/index.html";
    }
}
