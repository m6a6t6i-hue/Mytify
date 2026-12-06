/// A read-only tree of catalogued locations. Duplicate content may occur in
/// multiple folders but a playback queue contains each track ID only once.
class FolderLocation {
  final String id,name;
  final List<String> folders;
  final bool available;
  const FolderLocation(this.id,this.name,this.folders,this.available);
  factory FolderLocation.fromJson(Map<String,dynamic> j)=>FolderLocation(
    j['id'] as String,j['name'] as String,
    List.unmodifiable((j['folders'] as List).cast<String>()),j['available']==true);
}

class FolderNode {
  final String name;
  final Map<String,FolderNode> children={};
  final List<FolderLocation> files=[];
  FolderNode(this.name);
  factory FolderNode.build(Iterable<FolderLocation> rows){
    final root=FolderNode('');
    for(final row in rows){
      var node=root;
      for(final part in row.folders){
        node=node.children.putIfAbsent(part,()=>FolderNode(part));
      }
      node.files.add(row);
    }
    return root;
  }
  FolderNode? at(List<String> path){
    FolderNode? current=this;
    for(final part in path){
      current=current?.children[part];
      if(current==null)return null;
    }
    return current;
  }
  List<FolderNode> orderedChildren()=>children.values.toList()..sort((a,b)=>naturalFileCompare(a.name,b.name));
  List<FolderLocation> orderedFiles()=>List.of(files)..sort((a,b){
    final cmp=naturalFileCompare(a.name,b.name);
    return cmp!=0?cmp:a.id.compareTo(b.id);
  });
  Iterable<FolderLocation> recursiveFiles() sync*{
    yield* orderedFiles();
    for(final child in orderedChildren()){yield* child.recursiveFiles();}
  }
}
final _fileParts=RegExp(r'\d+|\D+');
int naturalFileCompare(String a,String b){
  final x=_fileParts.allMatches(a.toLowerCase()).map((m)=>m[0]!).toList();
  final y=_fileParts.allMatches(b.toLowerCase()).map((m)=>m[0]!).toList();
  for(var i=0;i<x.length && i<y.length;i++){
    final n=int.tryParse(x[i]),m=int.tryParse(y[i]);
    final cmp=n!=null && m!=null?n.compareTo(m):x[i].compareTo(y[i]);
    if(cmp!=0)return cmp;
  }
  final cmp=x.length.compareTo(y.length);
  return cmp!=0?cmp:a.compareTo(b);
}
