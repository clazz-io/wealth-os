package cn.wealthos.platform;

import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackages={"cn.wealthos.ledger","cn.wealthos.statements"})
class LedgerErrors {
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Void> handleDatabaseError(DataAccessException error) {
        for (Throwable cause=error; cause!=null; cause=cause.getCause()) {
            if (cause instanceof SQLException sql) {
                int status = switch (sql.getSQLState()) {
                    case "WX403" -> 403;
                    case "WX404" -> 404;
                    case "WX409" -> 409;
                    case "WX422","22003","22P02","23514" -> 422;
                    default -> 500;
                };
                if (status != 500) return ResponseEntity.status(status).build();
            }
        }
        throw error;
    }
}
