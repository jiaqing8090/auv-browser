package com.auv.browser;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;
import com.journeyapps.barcodescanner.BarcodeCallback;
import com.journeyapps.barcodescanner.BarcodeResult;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.google.zxing.ResultPoint;
import java.util.List;

public class ScanActivity extends Activity {
  private static final int CAMERA=51, PICK=52;
  private DecoratedBarcodeView scanner;
  private boolean picker;
  private boolean torch;
  @Override protected void onCreate(Bundle b){super.onCreate(b);getWindow().setStatusBarColor(0x33000000);getWindow().setNavigationBarColor(0x22000000);setContentView(R.layout.activity_scan);scanner=findViewById(R.id.barcode_scanner);scanner.decodeContinuous(new BarcodeCallback(){@Override public void barcodeResult(BarcodeResult r){if(r!=null&&r.getText()!=null){scanner.pause();Intent i=new Intent();i.putExtra("scan_result",r.getText());setResult(RESULT_OK,i);finish();}}@Override public void possibleResultPoints(List<ResultPoint> p){}});findViewById(R.id.scan_back).setOnClickListener(v->finish());findViewById(R.id.scan_flash).setOnClickListener(v->{torch=!torch;try{if(torch)scanner.setTorchOn();else scanner.setTorchOff();}catch(Exception e){torch=false;Toast.makeText(this,"手电筒不可用",Toast.LENGTH_SHORT).show();}});findViewById(R.id.scan_gallery).setOnClickListener(v->{picker=true;scanner.pause();Intent i=new Intent(Intent.ACTION_GET_CONTENT);i.setType("image/*");startActivityForResult(Intent.createChooser(i,"选择二维码图片"),PICK);});if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA);}
  @Override protected void onResume(){super.onResume();if(scanner!=null&&!picker&&checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)scanner.resume();}
  @Override protected void onPause(){if(scanner!=null){try{scanner.setTorchOff();}catch(Exception ignored){}scanner.pause();}super.onPause();}
  @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==CAMERA){if(g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)scanner.resume();else{Toast.makeText(this,"需要相机权限才能扫描二维码",Toast.LENGTH_LONG).show();finish();}}}
  @Override protected void onActivityResult(int r,int result,Intent data){super.onActivityResult(r,result,data);if(r==PICK){picker=false;if(result==RESULT_OK&&data!=null&&data.getData()!=null){try{String text=decode(data.getData());if(text!=null){Intent out=new Intent();out.putExtra("scan_result",text);setResult(RESULT_OK,out);finish();return;}}catch(Exception ignored){}Toast.makeText(this,"图片中没有识别到二维码",Toast.LENGTH_SHORT).show();}if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)scanner.resume();}}
  private String decode(Uri u)throws Exception{android.graphics.Bitmap b=android.provider.MediaStore.Images.Media.getBitmap(getContentResolver(),u);if(b==null)return null;try{int w=b.getWidth(),h=b.getHeight();int[] px=new int[w*h];b.getPixels(px,0,w,0,0,w,h);com.google.zxing.BinaryBitmap image=new com.google.zxing.BinaryBitmap(new com.google.zxing.common.HybridBinarizer(new com.google.zxing.RGBLuminanceSource(w,h,px)));return new com.google.zxing.MultiFormatReader().decode(image).getText();}finally{b.recycle();}}
}
