package com.coloop;

import org.springframework.boot.autoconfigure.SpringBootApplication;

import com.coloop.cli.ColoopCli;

/** 程序入口：由 picocli 解析命令行；各命令按需启动所需的 Spring 上下文。 */
@SpringBootApplication
public class ColoopApplication {
    public static void main(String[] args) {
        System.exit(ColoopCli.run(args));
    }
}
