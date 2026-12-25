package com.qingchat.app;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
public class Smoke {
 public static void main(String[] args) throws Exception {
  LoopbackServer server=new LoopbackServer();
  try {
   Models.PendingAuth p=OAuthPkce.createPending(true,null,null,false,server.getRedirectUri(),0);
   String auth=OAuthPkce.buildAuthorizationUrl(Endpoints.PRODUCTION,p,"local-test",null,null);
   if(!auth.contains("code_challenge_method=S256")||auth.contains(p.codeVerifier))throw new AssertionError();
   String query="state="+p.state+"&code=localtest&client_id=local-test";
   FutureTask<String> callback=new FutureTask<>(()->server.awaitCallback(3500));new Thread(callback).start();
   HttpURLConnection conn=(HttpURLConnection)URI.create(server.getRedirectUri()+"?"+query).toURL().openConnection(Proxy.NO_PROXY);
   conn.setReadTimeout(4000);if(conn.getResponseCode()!=200)throw new AssertionError();conn.disconnect();
   OAuthPkce.parseCallback(callback.get(),p,1);
   for(String q:new String[]{query+"&state=x",query.replace(p.state,"wrong"),query.split("&client_id")[0]}){
    try{OAuthPkce.parseCallback(q,p,1);throw new AssertionError();}catch(AuthException expected){}
   }
   try{OAuthPkce.parseCallback(query,p,p.expiresAtMs+1);throw new AssertionError();}catch(AuthException expected){}
  }finally{server.close();}
  StringBuilder text=new StringBuilder();String s=": ping\r\nevent: delta\r\ndata: 你\r\ndata: 好\r\n\r\n";
  CancelToken token=new CancelToken();SseParser.parse(new StringReader(s),token,(e,d)->text.append(e).append(d));
  token.cancel();SseParser.parse(new StringReader(s),token,(e,d)->{throw new AssertionError();});
  if(!text.toString().equals("delta你\n好"))throw new AssertionError();
  System.out.println("PASS local browser callback, PKCE, invalid/expired callbacks, SSE, cancellation");
 }
}
