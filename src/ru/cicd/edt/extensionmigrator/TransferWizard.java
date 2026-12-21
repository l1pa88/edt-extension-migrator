package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.regex.Pattern;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jface.dialogs.*;
import org.eclipse.jface.resource.JFaceResources;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.*;
import org.eclipse.swt.graphics.*;
import org.eclipse.swt.layout.*;
import org.eclipse.swt.widgets.*;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.*;
import ru.cicd.edt.extensionmigrator.TransferPlan.Item;
import ru.cicd.edt.extensionmigrator.TransferSession.Draft;

final class TransferWizard extends TitleAreaDialog {
    private static final String[] TITLES={"Источник и расширение","План переноса","Согласование изменений","Применение","Результат"};
    private static final int BACK=IDialogConstants.CLIENT_ID+1, NEXT=BACK+1, UNDO=NEXT+1;
    private final StackLayout stack=new StackLayout();
    private final Composite[] pages=new Composite[5];
    private final IProject initial;
    private Composite body;
    private Label route,sourceInfo,planInfo,reviewInfo,summary;
    private Combo projects,extensions,branches,draftList,way;
    private Text search,info,confirmation,resultInfo,find;
    private Label matches;
    private Label resultLabel;
    private Tree tree,metadataTree;
    private Button rawXml,resetDraft;
    private Composite reviewBody;
    private final StackLayout reviewStack=new StackLayout();
    private SashForm codeSplit;
    private TreeEditor cell;
    private StyledText release,diff,result,planDiff;
    private Table outcomes;
    private Button confirm,showCurrent,resolve,repeat;
    private int step;
    private final Map<String,IProject> main=new TreeMap<>(), related=new TreeMap<>();
    private List<String> local=List.of();
    private final Map<RGB,Color> colors=new HashMap<>();
    private Path root;
    private Branch current;
    private String dev;
    private TransferSession session;
    private Draft active;
    private boolean loading,forceReload;

    TransferWizard(Shell shell,IProject initial) {
        super(shell);
        this.initial=initial;
        setBlockOnOpen(false);
        setShellStyle((getShellStyle() & ~(SWT.APPLICATION_MODAL|SWT.PRIMARY_MODAL|SWT.SYSTEM_MODAL))|SWT.RESIZE|SWT.MAX|SWT.MIN);
    }

    @Override protected Point getInitialSize() {
        var area=getParentShell().getMonitor().getClientArea();
        return new Point(Math.min(1540,area.width-40),Math.min(940,area.height-50));
    }
    private static GridData fill() {return new GridData(SWT.FILL,SWT.FILL,true,true);}
    private static GridData across() {return new GridData(SWT.FILL,SWT.CENTER,true,false);}
    private static Composite area(Composite parent,int columns) {
        Composite panel=new Composite(parent,SWT.NONE);
        panel.setLayout(new GridLayout(columns,false));panel.setLayoutData(fill());return panel;
    }
    private static Label label(Composite parent,String text) {
        Label l=new Label(parent,SWT.NONE);l.setText(text);l.setLayoutData(across());return l;
    }
    private static Combo combo(Composite parent) {
        Combo box=new Combo(parent,SWT.READ_ONLY|SWT.DROP_DOWN);
        box.setLayoutData(across());box.setVisibleItemCount(18);return box;
    }
    private static Button button(Composite parent,String text,Runnable run) {
        Button b=new Button(parent,SWT.PUSH);b.setText(text);b.addListener(SWT.Selection,e->run.run());return b;
    }
    private static Text notes(Composite parent,int height) {
        Text text=new Text(parent,SWT.READ_ONLY|SWT.BORDER|SWT.MULTI|SWT.V_SCROLL|SWT.WRAP);
        GridData data=height==0?fill():across();if(height>0)data.heightHint=height;text.setLayoutData(data);return text;
    }
    @Override protected Control createDialogArea(Composite parent) {
        Composite area=(Composite)super.createDialogArea(parent);
        Composite margin=area(area,1);
        route=label(margin,"");
        route.setFont(JFaceResources.getFontRegistry().getBold(JFaceResources.DEFAULT_FONT));
        body=new Composite(margin,SWT.NONE);
        body.setLayoutData(fill());body.setLayout(stack);
        for(int i=0;i<pages.length;i++) pages[i]=area(body,1);
        sourcePage();planPage();reviewPage();applyPage();resultsPage();
        stack.topControl=pages[0];
        body.addDisposeListener(e->colors.values().forEach(Color::dispose));
        return area;
    }
    @Override protected void createButtonsForButtonBar(Composite parent) {
        createButton(parent,UNDO,"Откатить операцию…",false);
        createButton(parent,BACK,"← Назад",false);
        createButton(parent,NEXT,"Далее →",true);
        createButton(parent,IDialogConstants.CANCEL_ID,"Отмена",false);
        show(0);
    }
    @Override public void create() {
        super.create();
        getShell().setText("Перенос доработок в расширение");
        getShell().getDisplay().asyncExec(()->{if(!body.isDisposed()) loadProjects();});
    }
    private void show(int page) {
        closeCell();
        step=page;stack.topControl=pages[page];body.layout(true,true);
        setErrorMessage(null);setTitle("Шаг "+(page+1)+" из 5. "+TITLES[page]);
        setMessage(switch(page) {
            case 0 -> "Выберите локальную ветку задачи. Основой переноса служит текущая ветка проекта.";
            case 1 -> session.plan.complete()?"Изменений для записи нет. Нажмите «Готово» или «Назад» для выбора другой задачи.":session.plan.items.stream().allMatch(i->i.options.isEmpty())?"Выберите строку, чтобы увидеть причину и дальнейшие действия. Автоматический перенос недоступен.":"Отметьте объекты или отдельные методы. Выберите строку метода для изменения директивы.";
            case 2 -> "Сверьте каждый файл. Код разрешено редактировать внутри парных маркеров задачи.";
            case 3 -> "До нажатия кнопки применения рабочие файлы и ветки остаются без изменений.";
            default -> "Для перехода к ошибке EDT дважды щёлкните строку с маркером. Откат доступен до закрытия окна.";
        });
        StringJoiner trail=new StringJoiner("     ›     ");
        for(int i=0;i<5;i++) trail.add((i==page?"●  ":i<page?"✓  ":"")+(i+1)+". "+TITLES[i]);
        route.setText(trail.toString());
        navigation();
    }
    private void navigation() {
        if (getButton(NEXT)==null) return;
        var next=getButton(NEXT);
        next.setText(step==4 || step==1 && session.plan.complete()?"Готово":step==3?session.reopen()?"Открыть и пересчитать":"Применить":step==0?"Построить план →":"Далее →");
        next.setEnabled(switch(step) {
            case 0 -> root!=null && dev!=null && branches.getSelectionIndex()>=0 && extensions.getSelectionIndex()>=0;
            case 1 -> session!=null && (session.plan.complete() || session.plan.items.stream().anyMatch(i->i.checked));
            case 2 -> session.drafts.stream().allMatch(d->d.reviewed && d.problem.isBlank());
            case 3 -> session.extensionBranch!=null;
            default -> true;
        });
        getButton(BACK).setEnabled(step>0 && step<4);
        getButton(UNDO).setVisible(step==4 && session!=null && session.canUndo());
        getButton(IDialogConstants.CANCEL_ID).setVisible(step<4);
        for(int id:new int[]{NEXT,UNDO,BACK}) setButtonLayoutData(getButton(id));
        next.getParent().layout(true,true);
        next.getParent().getParent().layout(true);
        getShell().setDefaultButton(step==3?null:next);
    }

    @FunctionalInterface interface Operation {void run(IProgressMonitor monitor) throws Exception;}
    private boolean work(boolean cancellable,Operation operation) {
        setErrorMessage(null);
        try {
            new ProgressMonitorDialog(getShell()).run(true,cancellable,monitor->{
                try {operation.run(monitor);}
                catch(InterruptedException ex) {throw ex;}
                catch(Exception|LinkageError ex) {throw new InvocationTargetException(ex);}
                finally {monitor.done();}
            });
            return true;
        } catch(InterruptedException ex) {setErrorMessage("Операция отменена.");}
        catch(InvocationTargetException ex) {setErrorMessage(describeFailure(ex.getCause()));}
        return false;
    }

    private void sourcePage() {
        Composite page=pages[0];
        var form=area(page,2);
        form.setLayoutData(across());
        ((GridLayout)form.getLayout()).verticalSpacing=14;
        new Label(form,SWT.NONE).setText("Основной проект");projects=combo(form);
        new Label(form,SWT.NONE).setText("Фильтр веток");
        search=new Text(form,SWT.SEARCH|SWT.ICON_CANCEL|SWT.BORDER);search.setMessage("Номер задачи или часть имени");search.setLayoutData(across());
        new Label(form,SWT.NONE).setText("Локальная ветка задачи");branches=combo(form);
        new Label(form,SWT.NONE).setText("Целевое расширение");extensions=combo(form);
        sourceInfo=label(page,"");
        button(page,"Обновить список проектов и веток",this::loadProjects);
        projects.addListener(SWT.Selection,e->loadBranches());
        search.addModifyListener(e->filter());
        branches.addListener(SWT.Selection,e->sourceChanged());
        extensions.addListener(SWT.Selection,e->sourceChanged());
    }

    private void loadProjects() {
        forceReload=true;
        String previous=projects.getText();
        main.clear();projects.removeAll();
        for(var p:ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            try {
                if (p.isAccessible() && p.getLocation()!=null && !p.hasNature("com._1c.g5.v8.dt.core.V8ExtensionNature")
                        && p.getFile("src/Configuration/Configuration.mdo").exists()) main.put(p.getName(),p);
            } catch(Exception ignored) { }
        }
        projects.setItems(main.keySet().toArray(String[]::new));
        if(main.containsKey(previous)) projects.setText(previous);
        else if(initial!=null && main.containsKey(initial.getName())) projects.setText(initial.getName());
        else if(!main.isEmpty()) projects.select(0);
        loadBranches();
    }
    private void loadBranches() {
        root=null;current=null;dev=null;related.clear();extensions.removeAll();local=List.of();branches.removeAll();search.setText("");
        IProject base=main.get(projects.getText());
        if (base==null) {setErrorMessage("Нет открытых проектов основной конфигурации.");navigation();return;}
        if(!work(true,m->{
            m.beginTask("Поиск расширений и локальных веток",IProgressMonitor.UNKNOWN);
            root=findGitRoot(base.getLocation().toFile().toPath());
            current=currentBranch(root);
            local=listBranches(root).stream().filter(n->!isDevelopmentBranch(n) && !n.equals(current.ref())).toList();
            dev=chooseDiffBase(root);
            for (var p:ResourcesPlugin.getWorkspace().getRoot().getProjects())
                if (p.isAccessible() && p.hasNature("com._1c.g5.v8.dt.core.V8ExtensionNature")
                        && base.getName().equals(readBaseProject(p))) related.put(p.getName(),p);
        })) {navigation();return;}
        extensions.setItems(related.keySet().toArray(String[]::new));
        if (related.size()==1) extensions.select(0);
        filter();
        String suggested=suggestedTaskSource(current.ref(),local);
        if(suggested!=null)branches.setText(suggested);
        sourceChanged();
        if (related.isEmpty()) setErrorMessage("Откройте связанный проект расширения в EDT.");
    }
    private void filter() {
        String query=search.getText().strip().toLowerCase(Locale.ROOT);
        String old=branches.getText();
        branches.setItems(local.stream().filter(n->n.toLowerCase(Locale.ROOT).contains(query)).toArray(String[]::new));
        if(branches.indexOf(old)>=0) branches.setText(old);
        sourceChanged();
    }
    private void sourceChanged() {
        sourceInfo.setText(current==null || dev==null?"":"Основа переноса: "+current.label()
                +"\nБаза сравнения: "+dev.replace("refs/heads/","")+" · общий предок с веткой задачи"
                +"\nВетка результата: "+Objects.toString(extensionBranchName(current.ref(),branches.getText()),"не определена"));
        pages[0].layout(true,true);navigation();
    }

    private void analyze() {
        var in=new TransferSession.Input(main.get(projects.getText()),related.get(extensions.getText()),root,current,branches.getText(),dev);
        if(!forceReload && session!=null && session.baseProject.equals(in.project()) && session.extensionProject.equals(in.extension())
                && session.source.equals(in.source()) && session.target.equals(current) && !session.switched) {
            show(1);return;
        }
        if(session!=null && !session.switched && session.cache.values().stream().anyMatch(d->d.history!=null && !d.history.preview().equals(d.result))
                && !MessageDialog.openQuestion(getShell(),"Другой источник","Перестроить план? Ручные правки черновиков текущего плана будут потеряны.")) return;
        if(!work(true,m->session=TransferSession.analyze(in,m)))return;
        forceReload=false;active=null;buildTree();show(1);
    }

    private void planPage() {
        var page=pages[1];
        planInfo=label(page,"");
        var split=new SashForm(page,SWT.HORIZONTAL);split.setLayoutData(fill());
        var left=area(split,1);
        var lookup=area(left,4);lookup.setLayoutData(across());
        find=new Text(lookup,SWT.SEARCH|SWT.ICON_CANCEL|SWT.BORDER);
        find.setMessage("Объект, метод или директива");find.setLayoutData(across());
        matches=label(lookup,"");matches.setLayoutData(new GridData(72,SWT.DEFAULT));
        button(lookup,"↑",()->findMatch(-1));
        button(lookup,"↓",()->findMatch(1));
        find.addListener(SWT.Modify,e->findMatch(0));
        find.addListener(SWT.DefaultSelection,e->{if(e.detail!=SWT.ICON_CANCEL)findMatch(1);});
        tree=new Tree(left,SWT.CHECK|SWT.FULL_SELECTION|SWT.BORDER|SWT.V_SCROLL|SWT.H_SCROLL);
        tree.setLayoutData(fill());tree.setHeaderVisible(true);tree.setLinesVisible(true);
        var name=new TreeColumn(tree,SWT.LEFT);name.setText("Объект / метод");name.setWidth(385);
        var mode=new TreeColumn(tree,SWT.LEFT);mode.setText("Способ переноса");mode.setWidth(170);
        var status=new TreeColumn(tree,SWT.LEFT);status.setText("Статус");status.setWidth(158);
        tree.addListener(SWT.Resize,e->name.setWidth(Math.max(290,tree.getClientArea().width-mode.getWidth()-status.getWidth()-4)));
        resolve=button(left,"Разрешить пересечения…",this::resolveSelected);resolve.setEnabled(false);
        var actions=area(left,3);actions.setLayoutData(across());
        button(actions,"Выбрать доступные",()->checkAll(true));
        button(actions,"Снять все",()->checkAll(false));
        way=combo(actions);
        var right=new SashForm(split,SWT.VERTICAL);
        info=notes(right,0);planDiff=code(right,true);right.setWeights(35,65);split.setWeights(47,53);
        tree.addListener(SWT.Selection,e->{
            if (!(e.item instanceof TreeItem row)) return;
            if(e.detail==SWT.CHECK) {
                checkTree(row,row.getChecked());
                updateChecks();
            }
            showRow(row);
        });
        cell=new TreeEditor(tree);
        cell.horizontalAlignment=SWT.LEFT;cell.grabHorizontal=true;
        tree.addDisposeListener(e->cell.dispose());
        tree.addListener(SWT.MouseDown,e->{
            var point=new Point(e.x,e.y);
            var row=tree.getItem(point);
            if(row==null || !row.getBounds(1).contains(point) || !(row.getData() instanceof Item item)
                    || item.options.size()<2) return;
            tree.getDisplay().asyncExec(()->{
                if(row.isDisposed() || step!=1)return;
                closeCell();tree.setSelection(row);showRow(row);
                Combo choices=new Combo(tree,SWT.READ_ONLY);
                choices.setItems(way.getItems());choices.select(way.getSelectionIndex());
                cell.setEditor(choices,row,1);
                choices.addListener(SWT.Selection,event->{
                    way.select(choices.getSelectionIndex());way.notifyListeners(SWT.Selection,new Event());
                    closeCell();
                });
                choices.addListener(SWT.FocusOut,event->{
                    if(!choices.isDisposed() && cell.getEditor()==choices) closeCell();
                });
                choices.setFocus();choices.setListVisible(true);
            });
        });
        way.addListener(SWT.Selection,e->{
            if(tree.getSelectionCount()==0)return;
            var row=tree.getSelection()[0];
            if(row.getData() instanceof Item item && way.getSelectionIndex()>=0) {
                item.choice=item.options.get(way.getSelectionIndex());
                row.setText(1,displayChoice(item));
                showRow(row);
            }
        });
    }

    private void findMatch(int step) {
        String query=find.getText().strip().toLowerCase(Locale.ROOT);
        matches.setText("");
        if(query.isEmpty() || tree==null)return;
        var found=new ArrayList<TreeItem>();
        var rows=new ArrayDeque<>(Arrays.asList(tree.getItems()));
        while(!rows.isEmpty()) {
            var row=rows.removeFirst();
            Object value=row.getData();
            String text=value instanceof Item i?i.name()+" "+i.choice+" "+i.status.label:value instanceof Change c?c.path()+" "+row.getText():"";
            if((text+" "+row.getText(1)).toLowerCase(Locale.ROOT).contains(query))found.add(row);
            for(int i=row.getItemCount()-1;i>=0;i--)rows.addFirst(row.getItem(i));
        }
        if(found.isEmpty()) {matches.setText("Нет");return;}
        int at=tree.getSelectionCount()==0?-1:found.indexOf(tree.getSelection()[0]);
        int index=step==0||at<0?0:Math.floorMod(at+step,found.size());
        var row=found.get(index);
        closeCell();tree.setSelection(row);tree.showItem(row);showRow(row);
        matches.setText((index+1)+" / "+found.size());
    }

    private void closeCell() {
        if(cell==null)return;
        var editor=cell.getEditor();
        if(editor!=null && !editor.isDisposed()) {
            cell.setEditor(null);
            editor.dispose();
        }
    }

    private static String displayChoice(Item item) {
        return item.method==null || item.choice.equals("Новый метод") || item.options.isEmpty()?item.choice:"&"+item.choice;
    }
    private TreeItem row(TreeItem parent,String text) {
        var r=parent==null?new TreeItem(tree,SWT.NONE):new TreeItem(parent,SWT.NONE);
        r.setText(text);return r;
    }
    private void status(TreeItem row,Item item) {
        row.setText(2,item.status.label);
        row.setBackground(2,switch(item.status) {
            case READY -> color(215,242,222);
            case REVIEW -> color(255,244,184);
            case CONFLICT -> color(255,222,189);
            case BLOCKED -> color(255,214,214);
        });
        row.setForeground(2,color(30,35,40));
    }
    private void buildTree() {
        closeCell();
        tree.setRedraw(false);
        try {
            tree.removeAll();way.removeAll();way.setEnabled(false);info.setText("");planDiff.setText("");
            Map<String,TreeItem> groups=new LinkedHashMap<>();
            var manual=new ArrayList<Item>();
            TreeItem first=null;
            for(var item:session.plan.items) {
                if(item.options.isEmpty()) {manual.add(item);continue;}
                var labels=TransferPlan.parents(item.file.path());
                if(item.method!=null && !item.file.path().contains("/Forms/") && !item.file.path().contains("/CommonModules/"))
                    labels.add(TransferPlan.module(item.file.path()));
                TreeItem parent=null;
                String key="";
                for (String part:labels) {
                    key+="/"+part;
                    if(!groups.containsKey(key))groups.put(key,row(parent,part));
                    parent=groups.get(key);
                }
                var leaf=row(parent,item.label());leaf.setData(item);
                leaf.setText(1,displayChoice(item));status(leaf,item);
                if(first==null) first=leaf;
            }
            for(var group:groups.values())group.setExpanded(true);
            if(!session.plan.links.isEmpty()) {
                var links=row(null,"Связанные объекты · "+session.plan.links.size());
                for(var c:session.plan.links) {
                    var r=row(links,String.join(" / ",TransferPlan.parents(c.path())));
                    r.setData(c);r.setText(1,isAdoptableMissing(c)?"Заимствовать":"Проверить");
                }
            }
            for(var state:List.of(TransferPlan.Status.CONFLICT,TransferPlan.Status.BLOCKED)) {
                var rows=manual.stream().filter(i->i.status==state).toList();
                if(rows.isEmpty())continue;
                var section=row(null,(state==TransferPlan.Status.CONFLICT?"Конфликты":"Перенос невозможен")+" · "+rows.size());
                for(var item:rows) {
                    var r=row(section,item.label()+" · "+String.join(" / ",TransferPlan.parents(item.file.path())));r.setData(item);status(r,item);
                    r.setText(1,item.file.conflict()?"Разрешить…":"—");
                    if(first==null)first=r;
                }
                section.setExpanded(true);
            }
            if(!session.plan.declined.isEmpty()) {
                var section=row(null,"Сохранён код релиза · "+session.plan.declined.size());
                for(var c:session.plan.declined) {
                    var r=row(section,TransferPlan.module(c.path())+" · "+String.join(" / ",TransferPlan.parents(c.path())));
                    r.setData(c);r.setText(1,"По решению автора");
                    if(first==null) first=r;
                }
                section.setExpanded(true);
            }
            if(!session.plan.included.isEmpty()) {
                var section=row(null,"Уже в основной конфигурации · "+session.plan.included.size());
                for(var c:session.plan.included) {
                    var r=row(section,TransferPlan.module(c.path())+" · "+String.join(" / ",TransferPlan.parents(c.path())));
                    r.setData(c);r.setText(1,"Перенос не нужен");
                    if(first==null) first=r;
                }
                section.setExpanded(true);
            }
            if(first!=null){tree.setSelection(first);showRow(first);}
            findMatch(0);
            updateChecks();
        } finally {tree.setRedraw(true);}
    }

    private void checkTree(TreeItem row,boolean enabled) {
        if(row.getData() instanceof Item i && !i.options.isEmpty())i.checked=enabled;
        for(var child:row.getItems())checkTree(child,enabled);
    }
    private void checkAll(boolean enabled) {
        for(var root:tree.getItems())checkTree(root,enabled);
        updateChecks();
    }
    private int[] refresh(TreeItem row) {
        int selected=0,total=0;
        if(row.getData() instanceof Item i && !i.options.isEmpty()){total=1;selected=i.checked?1:0;}
        for(var child:row.getItems()){var counts=refresh(child);selected+=counts[0];total+=counts[1];}
        row.setChecked(selected>0);row.setGrayed(selected>0 && selected<total);
        return new int[]{selected,total};
    }
    private void updateChecks() {
        int count=0,total=0;
        for(var row:tree.getItems()){int[] n=refresh(row);count+=n[0];total+=n[1];}
        var stats=new StringJoiner("  ·  ");
        for(var state:TransferPlan.Status.values()) {
            long n=session.plan.items.stream().filter(i->i.status==state).count();
            if(n>0)stats.add(state.label+" "+n);
        }
        planInfo.setText(session.plan.complete()?"Уже в "+session.target.ref()+" · "+session.plan.included.size()+"   ·   Оставлен релиз "+session.plan.declined.size()+"   —   ветка и файлы останутся без изменений":stats+"  ·  Выбрано "+count+" из "+total+(session.plan.included.isEmpty()?"":"  ·  В релизе "+session.plan.included.size())
                +"  ·  Сравнение "+session.diffBase+" → "+session.source+"  ·  "+session.action());
        setErrorMessage(null);navigation();
    }
    private void showRow(TreeItem row) {
        resolve.setEnabled(row.getData() instanceof Item selected && (selected.file.conflict() || session.decisions.containsKey(selected.file.path())) || row.getData() instanceof Change c && session.decisions.containsKey(c.path()));
        way.removeAll();way.setEnabled(false);
        if(row.getData() instanceof Item i) {
            if(i.method!=null && !i.options.isEmpty()) {
                way.setItems(i.options.stream().map(n->n.equals("Новый метод")?n:"&"+n).toArray(String[]::new));
                way.select(i.options.indexOf(i.choice));way.setEnabled(i.options.size()>1);
            }
            info.setText(i.status.label+" · "+i.label()+"\n"+(i.options.isEmpty()?TransferPlan.guidance(i)+"\n\n":TransferPlan.explain(i))+i.file.path()+"\n\n"+i.note);
            planDiff.setText(TransferPlan.diff(i.file.diff()));
            if(i.method!=null) scroll(planDiff,i.label());
        } else if(row.getData() instanceof Change c) {
            if(c.declined()) {
                info.setText("Вы оставили код релиза. Для пересмотра нажмите «Разрешить пересечения…».");
                planDiff.setText(TransferPlan.diff(c.diff()));return;
            }
            if(c.included()) {
                info.setText("Перенос не нужен. "+c.methodAnalysis()+"\nНиже показаны изменения задачи относительно предка. В "+session.target.ref()+" они уже учтены.\n\n"+c.path());
                planDiff.setText(TransferPlan.diff(c.diff()));
                return;
            }
            info.setText(c.dependencies()+"\n"+c.modelState());planDiff.setText("");
        } else {
            info.setText(row.getText()+"\nФлажок группы управляет выбором доступных дочерних элементов.");
            planDiff.setText("");
        }
    }

    private Color color(int r,int g,int b) {
        return colors.computeIfAbsent(new RGB(r,g,b),rgb->new Color(body.getDisplay(),rgb));
    }
    private static final Pattern TOKENS=Pattern.compile("(?iu)//.*|\"(?:\"\"|[^\"])*+\"|[&#][\\p{L}\\p{N}_]+|\\b(?:Процедура|Функция|КонецПроцедуры|КонецФункции|Если|Тогда|ИначеЕсли|Иначе|КонецЕсли|Для|Каждого|Из|По|Пока|Цикл|КонецЦикла|Новый|Возврат|Истина|Ложь|Неопределено|Экспорт|Попытка|Исключение|КонецПопытки|Прервать|Продолжить|Не|И|Или)\\b");
    private StyledText code(Composite parent,boolean patch) {
        StyledText view=new StyledText(parent,SWT.BORDER|SWT.MULTI|SWT.V_SCROLL|SWT.H_SCROLL);
        view.setLayoutData(fill());view.setEditable(false);
        view.setFont(JFaceResources.getTextFont());view.setTabs(4);view.setMargins(7,6,6,6);
        view.setBackground(color(30,30,30));view.setForeground(color(222,222,222));
        view.setSelectionBackground(color(38,79,120));view.setSelectionForeground(color(255,255,255));
        if(patch) view.addLineBackgroundListener(e->{
            if(e.lineText.length()>12) switch(e.lineText.charAt(12)) {
                case '+' -> e.lineBackground=color(31,67,46);
                case '-' -> e.lineBackground=color(84,39,43);
            }
        });
        view.addLineStyleListener(e->{
            var styles=new ArrayList<StyleRange>();
            int start=patch && e.lineText.length()>=13?13:0;
            if(start>0) styles.add(new StyleRange(e.lineOffset,start,color(160,170,182),null));
            var tokens=TOKENS.matcher(e.lineText).region(start,e.lineText.length());
            while(tokens.find()) {
                Color c=switch(tokens.group().charAt(0)) {
                    case '/' -> color(117,178,104);
                    case '"' -> color(223,155,128);
                    case '&','#' -> color(218,150,221);
                    default -> color(97,177,242);
                };
                styles.add(new StyleRange(e.lineOffset+tokens.start(),tokens.end()-tokens.start(),c,null));
            }
            e.styles=styles.toArray(StyleRange[]::new);
        });
        return view;
    }
    private static void scroll(StyledText text,String term) {
        int at=text.getText().toLowerCase(Locale.ROOT).indexOf(term.toLowerCase(Locale.ROOT));
        text.setTopIndex(at<0?0:Math.max(0,text.getLineAtOffset(at)-4));
    }
    private final Map<String,List<String>> edits=new HashMap<>();
    private void resolveSelected() {
        if(tree.getSelectionCount()!=1)return;
        Object selected=tree.getSelection()[0].getData();
        String path=selected instanceof Item item?item.file.path():((Change)selected).path();
        var data=new LocalGit.Conflicts[1];
        if(!work(true,m->data[0]=session.overlaps(path,m)))return;
        var model=data[0];
        String key=session.targetCommit+"/"+session.sourceCommit+"/"+session.diffBase+"/"+path;
        var values=new ArrayList<>(edits.getOrDefault(key,Collections.nCopies(model.blocks().size(),null)));
        int index=0;
        while(index<values.size()) {
            var dialog=new FragmentDialog(getShell(),model,index,values.get(index));
            if(dialog.open()!=IDialogConstants.OK_ID)return;
            values.set(index,dialog.value);
            index+=dialog.previous?-1:1;
        }
        var prior=session;
        if(prior.cache.values().stream().anyMatch(d->d.change.path().equals(path) && d.history!=null && !d.history.preview().equals(d.result))
                && !MessageDialog.openQuestion(getShell(),"Пересчёт","Черновик этого файла содержит правки. Перестроить его по новому решению?"))return;
        var updated=new TransferSession[1];
        edits.put(key,List.copyOf(values));
        if(!work(true,m->updated[0]=prior.resolve(path,model.resolve(values),m)))return;
        session=updated[0];active=null;find.setText("");buildTree();show(1);
        selectPath(tree.getItems(),path);
    }

    private boolean selectPath(TreeItem[] rows,String path) {
        for(var row:rows) {
            Object value=row.getData();
            if(value instanceof Item i && i.file.path().equals(path) || value instanceof Change c && c.path().equals(path)) {
                tree.setSelection(row);tree.showItem(row);showRow(row);return true;
            }
            if(selectPath(row.getItems(),path))return true;
        }
        return false;
    }

    final class FragmentDialog extends TitleAreaDialog {
        private final LocalGit.Conflicts model;
        private final int index;
        private StyledText editor;
        private String value;
        private boolean previous,extension,withoutHistory;
        FragmentDialog(Shell parent,LocalGit.Conflicts model,int index,String value) {
            super(parent);this.model=model;this.index=index;this.value=value;
            setShellStyle(getShellStyle()|SWT.RESIZE|SWT.MAX);
        }
        @Override protected Point getInitialSize() {
            Rectangle r=getShell().getMonitor().getClientArea();
            return new Point(Math.min(1280,r.width-40),Math.min(760,r.height-60));
        }
        @Override protected Control createDialogArea(Composite parent) {
            var container=(Composite)super.createDialogArea(parent);
            var block=model.blocks().get(index);
            setTitle("Пересечение "+(index+1)+" из "+model.blocks().size());
            setMessage("Согласуйте нижний фрагмент. Остальной код объединяется автоматически. Пустой результат удаляет спорные строки.");
            var pane=new SashForm(container,SWT.VERTICAL);pane.setLayoutData(fill());
            var compare=new SashForm(pane,SWT.HORIZONTAL);
            var a=area(compare,1);label(a,(extension?"Расширение":"Релиз")+" · строка "+block.releaseLine());
            var ancestor=area(compare,1);label(ancestor,withoutHistory?"Код релиза до вставки":extension?"Предыдущий перенос":"Общий предок · до изменений");
            code(ancestor,false).setText(block.ancestor());
            var b=area(compare,1);label(b,withoutHistory?"Новая вставка задачи":"Задача · строка "+block.taskLine());
            var left=code(a,false);var right=code(b,false);
            String before=model.fixed().get(index),after=model.fixed().get(index+1);
            String context=before.lines().skip(Math.max(0,before.lines().count()-4)).collect(java.util.stream.Collectors.joining("\n"));
            if(!context.isEmpty()) context+="\n";
            String tail=after.lines().limit(4).collect(java.util.stream.Collectors.joining("\n"));
            for(var view:List.of(left,right)) {
                String part=view==left?block.release():block.task();
                view.setText(context+part+tail);
                int start=(int)context.lines().count(),count=(int)part.lines().count();
                if(count>0)view.setLineBackground(start,count,view==left?color(84,39,43):color(31,67,46));
            }
            var lower=area(pane,1);
            var bar=area(lower,3);bar.setLayoutData(across());
            label(bar,"Результат · только спорные строки");
            button(bar,extension?"Оставить текущий код":"Оставить релиз",()->editor.setText(block.release()));
            button(bar,"Принять задачу",()->editor.setText(block.task()));
            editor=code(lower,false);editor.setEditable(true);
            editor.setText(value==null?block.release():value);
            return container;
        }
        @Override protected void createButtonsForButtonBar(Composite parent) {
            if(index>0)createButton(parent,BACK,"Назад",false);
            createButton(parent,IDialogConstants.OK_ID,index+1==model.blocks().size()?"Пересчитать план":"Следующий участок",false);
            createButton(parent,IDialogConstants.CANCEL_ID,"Отмена",false);
        }
        @Override protected void buttonPressed(int id) {
            if(id==BACK || id==IDialogConstants.OK_ID) {
                value=editor.getText();previous=id==BACK;okPressed();
            } else super.buttonPressed(id);
        }
    }

    private void reviewPage() {
        var page=pages[2];
        var bar=area(page,5);bar.setLayoutData(across());
        button(bar,"← Файл",()->selectDraft(draftList.getSelectionIndex()-1));
        draftList=combo(bar);
        button(bar,"Файл →",()->selectDraft(draftList.getSelectionIndex()+1));
        showCurrent=new Button(bar,SWT.CHECK);showCurrent.setText("Слева текущий модуль расширения");
        reviewInfo=label(page,"");
        rawXml=new Button(bar,SWT.CHECK);rawXml.setText("Показать XML");
        rawXml.addListener(SWT.Selection,e->reviewMode());
        reviewBody=new Composite(page,SWT.NONE);reviewBody.setLayoutData(fill());reviewBody.setLayout(reviewStack);
        metadataTree=new Tree(reviewBody,SWT.BORDER|SWT.FULL_SELECTION|SWT.V_SCROLL|SWT.H_SCROLL);
        metadataTree.setHeaderVisible(true);metadataTree.setLinesVisible(true);
        for(var name:List.of("Элемент или свойство","В релизе","В расширении сейчас","План переноса")) {
            var column=new TreeColumn(metadataTree,SWT.LEFT);column.setText(name);
        }
        metadataTree.addListener(SWT.Resize,e->{
            int w=Math.max(840,metadataTree.getClientArea().width-6);
            int i=0;
            for(int weight:new int[]{38,16,20,26})metadataTree.getColumn(i++).setWidth(w*weight/100);
        });
        var split=new SashForm(reviewBody,SWT.HORIZONTAL);codeSplit=split;
        var a=area(split,1);var left=label(a,"Основная конфигурация релиза");release=code(a,false);
        var b=area(split,1);label(b,"Изменения задачи");diff=code(b,true);
        var c=area(split,1);resultLabel=label(c,"Результат в расширении");result=code(c,false);
        split.setWeights(31,34,35);
        var actions=area(page,4);actions.setLayoutData(across());
        repeat=button(actions,"Согласовать пересечения…",this::resolveRepeat);
        confirm=button(actions,"Согласовать и продолжить →",this::approve);
        resetDraft=button(actions,"Восстановить черновик",()->{
            if(active!=null && active.history!=null && MessageDialog.openQuestion(getShell(),"Черновик","Сбросить правки текущего черновика?")) {
                if(active.overlap!=null) {
                    active.resolved=false;active.answers=Collections.nCopies(active.overlap.blocks().size(),null);
                    active.conflict="Согласуйте пересечения с текущим модулем.";
                    result.setEditable(false);result.setText(active.history.preview());
                } else result.setText(active.history.preview());
            }
        });
        button(actions,"Исключить файл",()->{
            if(active==null)return;
            for(var item:active.selection)item.checked=false;
            updateChecks();show(1);
        });
        showCurrent.addListener(SWT.Selection,e->{
            left.setText(showCurrent.getSelection()?"Сейчас в расширении":"Основная конфигурация релиза");
            left.getParent().layout(true);
            if(active!=null)leftText();
        });
        draftList.addListener(SWT.Selection,e->selectDraft(draftList.getSelectionIndex()));
        result.addModifyListener(e->{
            if(loading || active==null || active.history==null)return;
            active.result=result.getText();active.reviewed=false;
            reviewLabels();navigation();
        });
    }
    private void resolveRepeat() {
        var d=active;
        var model=d.overlap;
        if(d.resolved && !MessageDialog.openQuestion(getShell(),"Пересмотр решения","Заново собрать черновик по участкам? Правки в правой панели будут сброшены."))return;
        var choices=new ArrayList<>(d.answers);
        int index=0;
        while(index<choices.size()) {
            var dialog=new FragmentDialog(getShell(),model,index,choices.get(index));
            dialog.extension=true;dialog.withoutHistory=d.history.review()!=null;
            if(dialog.open()!=IDialogConstants.OK_ID)return;
            choices.set(index,dialog.value);
            index+=dialog.previous?-1:1;
        }
        try {
            String text=model.resolve(choices);
            ControlledMerge.protect(d.history.preview(),text,session.taskMarker());
            d.answers=List.copyOf(choices);
            d.resolved=true;
            d.conflict="Пересечения согласованы. Проверьте результат перед применением.";
            result.setEditable(true);result.setText(text);setErrorMessage(null);
        } catch(IOException ex) {setErrorMessage(ex.getMessage());}
    }
    private void leftText() {
        release.setText(showCurrent.getSelection()?active.original:active.release);
        scroll(release,active.selection.get(0).label());
    }
    private void reviewLabels() {
        int index=active==null?-1:session.drafts.indexOf(active);
        draftList.setItems(session.drafts.stream().map(d->(d.reviewed?"✓ ":!d.problem.isBlank()?"⚠ ":"○ ")+d.title()).toArray(String[]::new));
        draftList.select(index);
        if(active!=null) {
            reviewInfo.setText(!active.problem.isBlank()?"⚠ "+active.problem:
                    !active.conflict.isBlank()?"⚠ "+active.conflict:!active.warnings().isEmpty()?"⚠ Требуется проверка методов · "+active.warnings().size()+". Сверьте директивы, параметры и вызовы с релизом.":active.shared?"Общая вставка нескольких задач. Проверьте порядок выполнения перед согласованием.":active.history==null?"Согласуйте изменения метаданных. Связи и обработчики будут проверены перед записью."
                    :"Согласовано "+session.drafts.stream().filter(d->d.reviewed).count()+" из "+session.drafts.size()
                    +"  ·  "+String.join(", ",active.selection.stream().map(Item::label).toList()));
            repeat.setEnabled(active.overlap!=null);
            confirm.setEnabled(active.problem.isBlank() && (active.overlap==null || active.resolved));
        }
        pages[2].layout(true,true);
    }
    private void reviewMode() {
        boolean xml=active!=null && !active.metadata.isEmpty();
        boolean structured=xml && !rawXml.getSelection();
        reviewStack.topControl=structured?metadataTree:codeSplit;
        resultLabel.setText(xml?"Описание операций":"Результат в расширении");
        rawXml.setEnabled(xml);
        showCurrent.setEnabled(!structured);
        resetDraft.setEnabled(active!=null && active.history!=null && active.problem.isBlank());
        reviewBody.layout(true,true);
        setMessage(xml?"Сверьте состав и привязки. В плане показаны изменения до назначения идентификаторов EDT.":
                "Сверьте каждый файл. Код разрешено редактировать внутри парных маркеров задачи.");
    }

    private void metadataRow(TreeItem parent,MetadataReview.Row row) {
        var item=parent==null?new TreeItem(metadataTree,SWT.NONE):new TreeItem(parent,SWT.NONE);
        item.setText(new String[]{row.name(),row.release(),row.extension(),row.planned()});
        if(!row.planned().isBlank())item.setFont(3,JFaceResources.getFontRegistry().getBold(JFaceResources.DEFAULT_FONT));
        for(var nested:row.children())metadataRow(item,nested);
        item.setExpanded(true);
    }

    private void selectDraft(int index) {
        if(index<0 || index>=session.drafts.size())return;
        setErrorMessage(null);loading=true;
        try {
            active=session.drafts.get(index);reviewLabels();
            metadataTree.setRedraw(false);
            try {
                metadataTree.removeAll();
                for(var row:active.metadata)metadataRow(null,row);
            } finally {metadataTree.setRedraw(true);}
            rawXml.setSelection(false);reviewMode();
            leftText();diff.setText(TransferPlan.diff(active.change.diff()));
            result.setEditable(active.history!=null && active.problem.isBlank() && (active.overlap==null || active.resolved));
            result.setText(active.problem.isBlank()?active.result:active.problem
                    +"\n\nВернитесь в план для выбора другого способа или исключите этот файл.");
            scroll(diff,active.selection.get(0).label());scroll(result,session.taskMarker()==null?"":session.taskMarker());
        } finally {loading=false;}
    }
    private void approve() {
        Draft draft=active;
        if(!work(true,m->{m.beginTask("Проверка черновика",IProgressMonitor.UNKNOWN);session.validate(draft);}))return;
        if(!draft.warnings().isEmpty()) {
            var details=new StringBuilder("Проверьте параметры, директивы и тело каждого метода. Код вне этих методов мог помешать разбору модуля.\n");
            for(var item:draft.warnings())details.append("\n• ").append(item.label()).append(" — ").append(item.reason);
            if(!MessageDialog.openQuestion(getShell(),"Требуется проверка",details+"\n\nСогласовать перечисленные методы?"))return;
        }
        if(draft.shared && !MessageDialog.openQuestion(getShell(),"Общая вставка",
                "В одном блоке #Вставка находится код нескольких задач. Проверьте порядок выполнения и зависимости между операторами. Согласовать этот порядок?"))return;
        if(!draft.conflict.isBlank() && !MessageDialog.openQuestion(getShell(),"Разрешение конфликта",
                "Записать в план отредактированный результат вместо пересекающихся правок внутри маркеров задачи?"))return;
        draft.reviewed=true;reviewLabels();navigation();
        for(int i=1;i<=session.drafts.size();i++) {
            int next=(session.drafts.indexOf(draft)+i)%session.drafts.size();
            if(!session.drafts.get(next).reviewed){selectDraft(next);return;}
        }
        application();
    }

    private void applyPage() {
        var page=pages[3];
        label(page,"Согласованный план");
        confirmation=notes(page,0);
        label(page,"При ошибке мастер остановит перенос. На шаге результата можно откатить записи всей операции.");
    }
    private void application() {
        var text=new StringBuilder(session.action()).append("\nРасширение: ").append(session.extensionProject.getName());
        if(session.reopen()) text.append("\n\nВетка уже содержит другие коммиты. Сначала мастер откроет её и пересчитает план. Согласуйте результат повторно.");
        text.append("\n\nЗаимствовать объектов: ").append(session.missing.size());
        for(var c:session.missing) text.append("\n    • ").append(String.join(" / ",TransferPlan.parents(c.path())));
        text.append("\n\nЗаписать файлов: ").append(session.drafts.size());
        for(var draft:session.drafts) {
            text.append("\n\n").append(draft.title());
            for(var item:draft.selection) text.append("\n    ✓ ").append(item.label()).append("   ").append(displayChoice(item)).append(item.status==TransferPlan.Status.REVIEW?"   ·   Проверено вручную":"");
            if(draft.change.properties()!=null) text.append('\n').append(draft.result);
            if(!draft.change.dependencies().isBlank()) text.append('\n').append(draft.change.dependencies());
        }
        text.append("\n\nВыполнить сборку и проверку EDT.");
        text.append("\nОстанется без переноса: ").append(session.plan.items.stream().filter(i->!i.checked).count());
        if(session.changes.stream().anyMatch(c->RightsReview.role(c.path()))) text.append("\nПрава ролей требуют отдельной проверки.");
        confirmation.setText(text.toString());
        show(3);
    }
    private void resultsPage() {
        var page=pages[4];summary=label(page,"");
        outcomes=new Table(page,SWT.BORDER|SWT.FULL_SELECTION|SWT.V_SCROLL|SWT.H_SCROLL);
        outcomes.setLayoutData(fill());outcomes.setHeaderVisible(true);outcomes.setLinesVisible(true);
        int[] widths={150,485,710};int i=0;
        for(String text:List.of("Статус","Объект / метод","Подробности")) {
            var col=new TableColumn(outcomes,SWT.LEFT);col.setText(text);col.setWidth(widths[i++]);
        }
        resultInfo=notes(page,105);
        outcomes.addListener(SWT.Selection,e->{
            if(e.item instanceof TableItem row) {
                var event=(TransferSession.Event)row.getData();
                resultInfo.setText(event.name()+"\n"+event.message());
            }
        });
        outcomes.addListener(SWT.DefaultSelection,e->{
            if(!(e.item instanceof TableItem row))return;
            var event=(TransferSession.Event)row.getData();
            if(event.marker()==null)return;
            try {
                var pageEditor=PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                if(event.marker() instanceof IMarker marker) {
                    if(!marker.exists())throw new IOException("Маркер уже удалён. Обновите список ошибок EDT.");
                    IDE.openEditor(pageEditor,marker);
                } else if (event.marker() instanceof ModelIssues.Problem problem) problem.open();
                getShell().setMinimized(true);
            } catch(Exception ex){setErrorMessage(describeFailure(ex));}
        });
    }
    private void report() {
        outcomes.removeAll();resultInfo.setText("");
        var counts=new LinkedHashMap<String,Integer>();
        for(var event:session.events) {
            counts.merge(event.status(),1,Integer::sum);
            var row=new TableItem(outcomes,SWT.NONE);
            row.setData(event);
            row.setText(new String[]{event.status(),event.name(),event.message().replace('\n',' ')});
            if(event.status().equals("Конфликт")||event.status().equals("Ошибка EDT"))
                row.setForeground(color(204,70,56));
        }
        summary.setText(counts.entrySet().stream().map(e->e.getKey()+" · "+e.getValue()).collect(java.util.stream.Collectors.joining("     ")));
        if(outcomes.getItemCount()>0) {
            var last=session.events.get(session.events.size()-1);
            resultInfo.setText(last.name()+"\n"+last.message());
        }
        show(4);
    }
    private void apply() {
        if(session.reopen()) {
            if(!MessageDialog.openQuestion(getShell(),"Открыть ветку","Ветка содержит другие коммиты. Открыть её и перестроить черновики? Текущие правки черновиков не будут записаны."))return;
            if(!work(false,m->session.openBranch(m))) {
                if(session.switched) {
                    session.events.add(new TransferSession.Event("Конфликт","Ветка открыта",getErrorMessage(),null));
                    report();
                }
                return;
            }
            current=new Branch(session.extensionBranch,session.extensionBranch);
            sourceChanged();show(0);analyze();return;
        }
        if(!MessageDialog.openQuestion(getShell(),"Применить план",
                session.action()+"\nЗаимствовать объектов: "+session.missing.size()+". Записать файлов: "+session.drafts.size()+". Продолжить?"))return;
        if(!work(false,session::apply))session.events.add(new TransferSession.Event("Конфликт","Операция не завершена",getErrorMessage(),null));
        report();
    }
    @Override protected void buttonPressed(int id) {
        if(id==BACK && step>0 && step<4) {show(step-1);return;}
        if(id==UNDO) {
            if(MessageDialog.openQuestion(getShell(),"Откат операции",
                    "Восстановить файлы расширения и историю переноса до начала операции? При смене ветки мастер вернётся на исходную. Созданная ветка сохранится.")
                    && work(false,session::rollback)) report();
            return;
        }
        if(id!=NEXT){super.buttonPressed(id);return;}
        switch(step) {
            case 0 -> analyze();
            case 1 -> {
                if(session.plan.complete()){okPressed();return;}
                if(!work(true,session::prepare))return;
                show(2);selectDraft(0);
            }
            case 2 -> application();
            case 3 -> apply();
            case 4 -> okPressed();
        }
    }
}
