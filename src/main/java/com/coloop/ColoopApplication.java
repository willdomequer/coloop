package com.coloop;

import org.springframework.boot.autoconfigure.SpringBootApplication;

import com.coloop.cli.ColoopCli;

/** Entry point: picocli parses the command line; commands start the Spring context they need. */
@SpringBootApplication
public class ColoopApplication {
    public static void main(String[] args) {
        System.exit(ColoopCli.run(args));
    }
}
