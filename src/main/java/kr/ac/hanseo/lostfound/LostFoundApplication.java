package kr.ac.hanseo.lostfound;

import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class LostFoundApplication {

    // 모든 시간은 한국 시간 기준 (DB DATETIME도 KST로 저장).
    // main()이 아니라 클래스 로딩 시점에 정해야 테스트(@SpringBootTest)에서도 똑같이 적용된다.
    // 그렇지 않으면 @CreationTimestamp는 컴퓨터 시간대, TimeProvider는 한국 시간을 써서 자정 근처에 날짜가 어긋난다.
    static {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
    }

    public static void main(String[] args) {
        SpringApplication.run(LostFoundApplication.class, args);
    }
}
