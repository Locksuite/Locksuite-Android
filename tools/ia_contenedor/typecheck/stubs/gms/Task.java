package com.google.android.gms.tasks;
import java.util.concurrent.Executor;
public abstract class Task<T> {
    public abstract boolean isComplete();
    public abstract boolean isSuccessful();
    public abstract T getResult();
    public abstract Exception getException();
    public abstract Task<T> addOnSuccessListener(OnSuccessListener<? super T> l);
    public abstract Task<T> addOnSuccessListener(Executor executor, OnSuccessListener<? super T> l);
    public abstract Task<T> addOnFailureListener(OnFailureListener l);
    public abstract Task<T> addOnFailureListener(Executor executor, OnFailureListener l);
    public abstract Task<T> addOnCompleteListener(OnCompleteListener<T> l);
    public abstract Task<T> addOnCompleteListener(Executor executor, OnCompleteListener<T> l);
}
