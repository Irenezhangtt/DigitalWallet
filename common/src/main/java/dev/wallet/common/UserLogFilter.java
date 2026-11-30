package dev.wallet.common;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

@Component
public class UserLogFilter extends OncePerRequestFilter {
    @Override protected void doFilterInternal(HttpServletRequest q,HttpServletResponse r,FilterChain c)
        throws ServletException,IOException {
        try { if(q.getUserPrincipal()!=null) MDC.put("userId",q.getUserPrincipal().getName()); c.doFilter(q,r); }
        finally { MDC.remove("userId"); }
    }
}
