package ca.allyscan.audit;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.rememberme.JdbcTokenRepositoryImpl;
import org.springframework.security.web.authentication.rememberme.PersistentTokenRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.security.SpringSessionBackedSessionRegistry;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final int REMEMBER_ME_VALIDITY_SECONDS = (int) TimeUnit.DAYS.toSeconds(30);

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public PersistentTokenRepository persistentTokenRepository(DataSource dataSource) {
        JdbcTokenRepositoryImpl repository = new JdbcTokenRepositoryImpl();
        repository.setDataSource(dataSource);
        return repository;
    }

    /** Looks up someone's open sessions in the database, so a password change can end them. */
    @Bean
    public SessionRegistry sessionRegistry(FindByIndexNameSessionRepository<? extends Session> sessions) {
        return new SpringSessionBackedSessionRegistry<>(sessions);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                    PersistentTokenRepository persistentTokenRepository,
                                                    UserDetailsService userDetailsService,
                                                    SessionRegistry sessionRegistry,
                                                    AccountThrottle accountThrottle) throws Exception {
        // Same as the default (return to the page that asked for a login, else home), plus the throttle.
        var loginSuccess = new SavedRequestAwareAuthenticationSuccessHandler() {
            @Override
            public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                                Authentication authentication) throws IOException, ServletException {
                accountThrottle.loginSucceeded(ClientIp.of(request), authentication.getName());
                super.onAuthenticationSuccess(request, response, authentication);
            }
        };

        http
            .addFilterBefore(new LoginThrottleFilter(accountThrottle), UsernamePasswordAuthenticationFilter.class)
            .sessionManagement(session -> session
                .maximumSessions(-1) // any number of devices; this is only here to track them
                .sessionRegistry(sessionRegistry)
                .expiredUrl("/login?expired")
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/account/**").authenticated()
                .requestMatchers(HttpMethod.POST, "/scans").authenticated()
                .requestMatchers("/login", "/register", "/forgot-password", "/reset-password").permitAll()
                .anyRequest().permitAll()
            )
            .formLogin(form -> form
                .loginPage("/login")
                .usernameParameter("email")
                .successHandler(loginSuccess)
                .permitAll()
            )
            .rememberMe(rememberMe -> rememberMe
                .tokenRepository(persistentTokenRepository)
                .userDetailsService(userDetailsService)
                .tokenValiditySeconds(REMEMBER_ME_VALIDITY_SECONDS)
                .key("allyscan-remember-me")
            )
            .logout(logout -> logout
                .logoutUrl("/logout")
                .logoutSuccessUrl("/")
                .permitAll()
            );

        return http.build();
    }
}
