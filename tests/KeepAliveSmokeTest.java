package tests;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public class KeepAliveSmokeTest {
  static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int p=-1, c;
    while((c=in.read())!=-1) { if(p=='\r' && c=='\n') { byte[] x=b.toByteArray(); return new String(x,0,x.length-1, StandardCharsets.US_ASCII); } b.write(c); p=c; }
    throw new EOFException();
  }
  static String request(Socket s, String path, boolean close) throws Exception {
    OutputStream out=s.getOutputStream(); InputStream in=s.getInputStream();
    out.write(("GET "+path+" HTTP/1.1\r\nHost: localhost\r\n"+(close?"Connection: close\r\n":"")+"\r\n").getBytes(StandardCharsets.US_ASCII)); out.flush();
    String status=readLine(in); int len=0; String line;
    while(!(line=readLine(in)).isEmpty()) if(line.toLowerCase().startsWith("content-length:")) len=Integer.parseInt(line.substring(line.indexOf(':')+1).trim());
    byte[] body=in.readNBytes(len);
    return status+" | "+new String(body,StandardCharsets.UTF_8);
  }
  public static void main(String[] args) throws Exception {
    try(Socket s=new Socket("127.0.0.1",Integer.parseInt(args[0]))) {
      s.setSoTimeout(3000);
      System.out.println(request(s,"/OnlineExam/api/metrics?cmd=METRICS",false));
      System.out.println(request(s,"/test",true));
    }
  }
}
