package kr.dartbatch.collector;

import kr.dartbatch.common.Bootstrap;
import kr.dartbatch.common.DiagnosticJob;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootConfiguration
@Import(DiagnosticJob.class)
public class CollectorApplication {
    public static void main(String[] args) {
        if (java.util.Arrays.equals(args, new String[]{"--watch"})) {
            System.exit(WatchJob.serve());
        }
        Class<?> configuration = System.getenv("DART_COLLECTION_MODE") == null
                ? CollectorApplication.class : CollectionJob.class;
        System.exit(Bootstrap.run(configuration, Bootstrap.Role.COLLECTOR, args));
    }

    @Bean
    DiagnosticJob.Probe collectorProbe() {
        return DiagnosticJob::checkMysqlDriver;
    }
}
