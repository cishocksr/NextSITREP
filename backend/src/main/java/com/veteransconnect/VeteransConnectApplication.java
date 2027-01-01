package com.veteransconnect;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class VeteransConnectApplication {

	public static void main(String[] args) {
		// One transport attempt per admission, including dropped GET connections (JDK 21).
		System.setProperty("jdk.httpclient.redirects.retrylimit", "1");
		SpringApplication.run(VeteransConnectApplication.class, args);
	}

}
