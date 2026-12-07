// OptiCore 低对比纹理保留台（开发机本地跑，不参与 APK 构建）
//
// 降噪最后一步是"平场复抹"，它按局部方差判平坦。这个台子量它到底吃掉了
// 多少低对比纹理：正弦条带，周期 3/5/9 px，振幅 6 级与 12 级（约 2.4% / 4.7% 对比），
// 各过一遍 ISO200 的整条管线，量基频幅度还剩多少。
//
// 编译：
//   g++ -O2 -std=c++17 -include algorithm -include array -I../app/src/main/cpp \
//       texture_test.cpp ../app/src/main/cpp/oc_pipeline.cpp ../app/src/main/cpp/oc_dng.cpp \
//       -o texture_test -lm -pthread
//
// 加 -DOC_NO_FLAT 可关掉平场复抹，用来 A/B。
#include "oc_api.h"
#include "oc_common.h"
#include <cstdio>
#include <cmath>
#include <random>
#include <vector>
using namespace oc;
static double amp_out(int P, double A, float iso){
  int W=640,H=480,uw=W/2,uh=H/2;
  std::mt19937 rng(5); std::normal_distribution<float> g(0,1);
  double sig = 0.0047;
  std::vector<unsigned char> y((size_t)W*H), uv((size_t)uw*uh*2,128);
  for(int yy=0;yy<H;++yy)for(int x=0;x<W;++x){
    double v = 0.42 + (A/255.0)*std::sin(2*3.14159265*x/P) + sig*g(rng);
    y[(size_t)yy*W+x]=(unsigned char)clampf(v*255.f,0,255);
  }
  std::vector<unsigned char> img((size_t)W*H*4,0);
  OcTail t{}; t.gains[0]=t.gains[1]=t.gains[2]=1.f;
  for(int i=0;i<9;++i)t.ccm[i]=(i%4==0)?1.f:0.f;
  t.exposure=1.f; t.iso=iso; t.denoise=0.65f; t.sharpen=0.55f;
  process_yuv(y.data(),uv.data(),uv.data()+(size_t)uw*uh,W,H,W,uw,1,img.data(),t,false);
  int yy=H/2; double re=0,im=0;
  for(int x=100;x<W-100;++x){ double v=img[((size_t)yy*W+x)*4];
    re+=v*std::cos(2*3.14159265*x/P); im+=v*std::sin(2*3.14159265*x/P); }
  return 2.0*std::sqrt(re*re+im*im)/(W-200);
}
int main(){
  printf("%-4s %-6s %8s %8s %8s\n","P","A(级)","in","out","保留");
  for(int P: {3,5,9}) for(double A: {6.0, 12.0}) {
    double in=A, out=amp_out(P,A,200.f);
    printf("%-4d %-6.0f %8.2f %8.2f %7.0f%%\n",P,A,in,out,100*out/in);
  }
}
