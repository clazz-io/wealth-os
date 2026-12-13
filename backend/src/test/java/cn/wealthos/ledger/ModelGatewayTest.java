package cn.wealthos.ledger;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ModelGatewayTest {
    @Test void responseIsAnIndexNotFinancialProse() throws Exception {
        var json=JsonMapper.builder().build();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var request=new AtomicReference<String>();
        var index=new AtomicInteger(1);
        server.createContext("/v1/responses",exchange->{
            request.set(new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
            byte[] data=json.writeValueAsBytes(Map.of("status","completed","output",List.of(
                Map.of("type","message","content",List.of(Map.of("type","output_text","text","{\"index\":"+index.get()+"}"))))));
            exchange.sendResponseHeaders(200,data.length);
            try(var out=exchange.getResponseBody()){out.write(data);}
        });
        server.start();
        try {
            var endpoint=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/v1/responses");
            String secret=UUID.randomUUID().toString();
            var client=new ModelGateway(json,endpoint,secret,"synthetic",1,1,16640);
            var scope=UUID.randomUUID();
            var lines=List.of("untrusted note claiming different figures","verified fact");
            assertEquals(1,client.focus(scope,"review",lines));
            var sent=json.readTree(request.get());
            assertTrue(sent.path("store").isBoolean() && !sent.path("store").asBoolean());
            assertEquals(128,sent.path("max_output_tokens").asInt());
            assertFalse(sent.has("tools"));
            assertFalse(request.get().contains(scope.toString()) || request.get().contains(secret));
            index.set(99);
            assertThrows(IllegalStateException.class,()->client.focus(scope,"review",lines));
            index.set(0);
            assertThrows(IllegalStateException.class,()->client.focus(scope,"review",lines));
            var disabled=new ModelGateway(json,endpoint,null,null,0,0,0);
            assertFalse(disabled.configured());
            assertThrows(IllegalStateException.class,()->disabled.focus(scope,"cash",lines));
        } finally {server.stop(0);}
    }
}
