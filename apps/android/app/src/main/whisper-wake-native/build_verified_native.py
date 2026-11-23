from pathlib import Path
import argparse,hashlib,json,subprocess,shutil,difflib,tarfile
REV='2eeeba56e9edd762b4b38467bab96c2517163158'
TAR_SHA='089b898aa83b24a8321e0fd554eeb0967fb03dd687e27f6374c72d3363b5b429'
HERE=Path(__file__).resolve().parent

def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--archive',type=Path,required=True);p.add_argument('--upstream',type=Path,required=True);p.add_argument('--ndk',type=Path,required=True);p.add_argument('--cmake-bin',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--abi',choices=['arm64-v8a','x86_64'],default='arm64-v8a');a=p.parse_args()
 a.output.mkdir(parents=True,exist_ok=True)
 assert sha(a.archive)==TAR_SHA,'Official pinned archive SHA256 mismatch'
 verified_files=0
 with tarfile.open(a.archive) as archive:
  for entry in archive.getmembers():
   if not entry.isfile():continue
   relative=Path(*Path(entry.name).parts[1:]);assert not relative.is_absolute() and '..' not in relative.parts
   local=a.upstream/relative
   assert local.is_file() and not local.is_symlink(),str(relative)
   assert sha(local)==hashlib.sha256(archive.extractfile(entry).read()).hexdigest(),'Upstream source mismatch: '+str(relative)
   verified_files+=1
 cpp=a.upstream/'src/whisper.cpp'; original=cpp.read_bytes();text=original.decode()
 # Exact upstream commit file pin, not a generic marker/check bypass.
 expected='d1e041704c12e20b8eb9596632db3b3b31046348dbb0e493f8a5ab8edd5f4376'
 assert sha(cpp)==expected,'Pinned upstream source mismatch (use a fresh unmodified checkout)'
 old='''const char * whisper_full_get_segment_text(struct whisper_context * ctx, int i_segment) {
    return ctx->state->result_all[i_segment].text.c_str();
}'''
 new=old+'''

// WalkMate JNI: return the byte length, not strlen(), under the caller's context lock.
extern "C" size_t whisper_full_get_segment_text_length(struct whisper_context * ctx, int i_segment) {
    return ctx->state->result_all[i_segment].text.size();
}'''
 assert text.count(old)==1;text=text.replace(old,new)
 # C-string append drops bytes after a token-internal NUL. Keep the exact same
 # vocabulary bytes, with explicit std::string length; no inference/token changes.
 old_token='text += whisper_token_to_str(ctx, tokens_cur[i].id);'
 new_token='text += ctx->vocab.id_to_token[tokens_cur[i].id];'
 assert text.count(old_token)==1;text=text.replace(old_token,new_token)
 cpp.write_bytes(text.encode())
 (a.output/'upstream-length-and-nul.patch').write_text(''.join(difflib.unified_diff(original.decode().splitlines(True),text.splitlines(True),fromfile='pinned/src/whisper.cpp',tofile='length-safe/src/whisper.cpp')),encoding='utf8')
 commands=[
 [str(a.cmake_bin/'cmake.exe'),'-G','Ninja','-S',str(HERE),'-B',str(a.output/'native'),'-DCMAKE_MAKE_PROGRAM='+str(a.cmake_bin/'ninja.exe'),'-DCMAKE_TOOLCHAIN_FILE='+str(a.ndk/'build/cmake/android.toolchain.cmake'),'-DANDROID_ABI='+a.abi,'-DANDROID_PLATFORM=android-26','-DCMAKE_BUILD_TYPE=Release','-DWHISPER_CPP_ROOT='+str(a.upstream),'-DGGML_NATIVE=OFF'] + (['-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON','-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384,-z,common-page-size=16384'] + ['-DGGML_'+feature+'=OFF' for feature in ['SSE42','AVX','AVX2','AVX_VNNI','AVX512','AVX512_VBMI','AVX512_VNNI','AVX512_BF16','FMA','F16C','BMI2','AMX_TILE','AMX_INT8','AMX_BF16']] if a.abi=='x86_64' else []),
 [str(a.cmake_bin/'cmake.exe'),'--build',str(a.output/'native'),'--target','wakeprobe','-j','2']]
 for index,cmd in enumerate(commands):
  with (a.output/('native-'+str(index)+'.log')).open('wb') as log:ret=subprocess.run(cmd,stdout=log,stderr=subprocess.STDOUT)
  assert ret.returncode==0, 'Native build failed: '+str(index)
 lib=a.output/'native/libwakeprobe.so';assert lib.is_file()
 record={'abi':a.abi,'cmake_sha256':sha(HERE/'CMakeLists.txt'),'builder_sha256':sha(HERE/'build_verified_native.py'),'whisper_revision':REV,'official_commit_tar_sha256':sha(a.archive),'verified_upstream_files':verified_files,'upstream_cpp_before':hashlib.sha256(original).hexdigest(),'upstream_cpp_after':sha(cpp),'bridge_sha256':sha(HERE/'wakeprobe.cpp'),'commands':commands,'library':str(lib),'library_sha256':sha(lib),'length_accessor':'full std::string bytes including NUL','token_text_change':'length-aware append only; no decoder/inference/model changes'}
 (a.output/'native-provenance.json').write_text(json.dumps(record,indent=2));print(json.dumps(record,indent=2))
if __name__=='__main__':main()
